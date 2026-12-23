/*
 * viewer-helper: the read-only root half of RF Card Viewer.
 *
 * The app starts it through su and talks to it on stdin/stdout, one line each way:
 *   hello          -> ok 1 <dci|qrtr>
 *   stat <path>    -> ok <size> | none
 *   read <path>    -> ok <hex>  | none
 * Failures answer "err <errno|0> <what>". Only paths under /rfc/ may be read; there is
 * deliberately no write, delete, sync or modem-restart command in this helper.
 *
 * It reaches the modem's DIAG command channel either through the vendor libdiag DCI
 * interface or directly over QRTR (DIAG service 4097, modem = processor 0, command
 * channel instance 1), then speaks EFS2 file commands (subsystem 0x13, alternate 0x3E):
 * OPEN=2 CLOSE=3 READ=4 STAT=15. Protocol layout follows the public reverse-engineering
 * in the Efira / RFCard Studio projects (GPL-3.0); this file is GPL-3.0 as well.
 */
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include <linux/qrtr.h>

#ifdef __ANDROID__
#include <android/dlext.h>
#include <dlfcn.h>
#include <sys/system_properties.h>
#endif

#define FILE_MAX (1024 * 1024)
#define EFS_PATH_MAX 80
#define EFS_CHUNK 512
#define EFS_ENOENT 2

static long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

/* ── QRTR transport ─────────────────────────────────────────────────────── */

static int qrtr_fd = -1;
static struct sockaddr_qrtr qrtr_modem;
static int qrtr_found;
static char qrtr_why[192] = "not looked up";

static int qrtr_wait(int fd, void *into, size_t room, long wait_ms, struct sockaddr_qrtr *from) {
    struct pollfd p = { .fd = fd, .events = POLLIN };
    int ready = poll(&p, 1, wait_ms < 0 ? 0 : (int)wait_ms);
    if (ready == 0 || (ready < 0 && errno == EINTR)) return 0;
    if (ready < 0) return -1;
    socklen_t size = sizeof *from;
    memset(from, 0, sizeof *from);
    ssize_t got = recvfrom(fd, into, room, MSG_DONTWAIT, (struct sockaddr *)from, &size);
    if (got < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
    return (int)got;
}

/* Asks the QRTR name service for DIAG (4097) servers; keeps the modem command server (instance 1). */
static int qrtr_find(void) {
    qrtr_found = 0;
    int fd = socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        snprintf(qrtr_why, sizeof qrtr_why, "qrtr socket: %s", strerror(errno));
        return 0;
    }
    struct sockaddr_qrtr names, from;
    socklen_t size = sizeof names;
    memset(&names, 0, sizeof names);
    struct qrtr_ctrl_pkt ask, told;
    memset(&ask, 0, sizeof ask);
    ask.cmd = QRTR_TYPE_NEW_LOOKUP;
    ask.server.service = 4097;
    int listed = 0;
    if (getsockname(fd, (struct sockaddr *)&names, &size) == 0) {
        names.sq_port = QRTR_PORT_CTRL;
        if (sendto(fd, &ask, sizeof ask, 0, (struct sockaddr *)&names, sizeof names) == (ssize_t)sizeof ask) {
            for (long until = now_ms() + 1000, left; (left = until - now_ms()) > 0;) {
                int got = qrtr_wait(fd, &told, sizeof told, left, &from);
                if (got < 0) break;
                if (got < (int)sizeof told || told.cmd != QRTR_TYPE_NEW_SERVER) continue;
                if (!told.server.service && !told.server.instance && !told.server.node && !told.server.port) break;
                if (told.server.service != 4097) continue;
                listed++;
                if (told.server.instance == 1 && told.server.port && !qrtr_found) {
                    memset(&qrtr_modem, 0, sizeof qrtr_modem);
                    qrtr_modem.sq_family = AF_QIPCRTR;
                    qrtr_modem.sq_node = told.server.node;
                    qrtr_modem.sq_port = told.server.port;
                    qrtr_found = 1;
                }
            }
        }
    }
    close(fd);
    snprintf(qrtr_why, sizeof qrtr_why, "%d DIAG servers listed", listed);
    return qrtr_found;
}

/* Answer framing: [7E][01][u16 len][packet][7E], optionally after a 4-byte prefix. */
static int qrtr_unframe(const unsigned char *d, int n, const unsigned char **packet) {
    for (int at = 0; at <= 4; at += 4) {
        const unsigned char *f = d + at;
        if (n - at < 5 || f[0] != 0x7E || f[1] != 0x01) continue;
        int length = f[2] | f[3] << 8;
        if (4 + length + 1 > n - at || f[4 + length] != 0x7E) continue;
        *packet = f + 4;
        return length;
    }
    return -1;
}

static int qrtr_answers(const unsigned char *req, int n, const unsigned char *packet, int length) {
    if (n < 1 || length < 1) return 0;
    if (packet[0] == req[0]) {
        int same = req[0] == 0x4B ? 4 : 1;
        if (same > n) same = n;
        return length >= same && !memcmp(packet, req, (size_t)same);
    }
    if ((packet[0] >= 0x13 && packet[0] <= 0x18) || packet[0] == 0x42) {
        int same = length - 1 < n ? length - 1 : n;
        return same >= 1 && !memcmp(packet + 1, req, (size_t)same);
    }
    return 0;
}

static int qrtr_lost(void) {
    if (qrtr_fd >= 0) close(qrtr_fd);
    qrtr_fd = -1;
    qrtr_found = 0;
    return -1;
}

static int qrtr_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
    static unsigned char datagram[16384];
    struct sockaddr_qrtr from;
    if (n < 1 || (!qrtr_found && !qrtr_find())) return -1;
    if (qrtr_fd < 0 && (qrtr_fd = socket(AF_QIPCRTR, SOCK_DGRAM | SOCK_CLOEXEC, 0)) < 0) return -1;
    while (qrtr_wait(qrtr_fd, datagram, sizeof datagram, 0, &from) > 0) { }
    if (sendto(qrtr_fd, req, (size_t)n, MSG_DONTWAIT,
               (const struct sockaddr *)&qrtr_modem, sizeof qrtr_modem) != (ssize_t)n)
        return qrtr_lost();
    for (long until = now_ms() + 2000, left; (left = until - now_ms()) > 0;) {
        const unsigned char *packet = NULL;
        int got = qrtr_wait(qrtr_fd, datagram, sizeof datagram, left, &from);
        if (got < 0) break;
        if (got == 0) continue;
        int from_modem = from.sq_node == qrtr_modem.sq_node && from.sq_port == qrtr_modem.sq_port;
        int length = from_modem ? qrtr_unframe(datagram, got, &packet) : -1;
        if (length < 0 || !qrtr_answers(req, n, packet, length)) continue;
        if (length > room) length = room;
        memcpy(rsp, packet, (size_t)length);
        return length;
    }
    return qrtr_lost();
}

/* ── libdiag DCI transport (Android only) ───────────────────────────────── */

#ifdef __ANDROID__
#define LIBDIAG "/vendor/lib64/libdiag.so"
#define DCI_NO_ERROR 1001

static struct {
    int (*init)(void *);
    int (*deinit)(void);
    int (*client_open)(int *, uint16_t *, int, void *);
    int (*client_close)(int *);
    int (*send)(int, unsigned char *, int, unsigned char *, int,
                void (*)(unsigned char *, int, void *), void *);
    int (*peripherals)(int, uint16_t *);
    int client, open;
    char why[192];
} dci;

static void *linker_call(const char *name) {
    static const char *const paths[] = { "/apex/com.android.runtime/lib64/bionic/libdl_android.so", "libdl_android.so" };
    for (size_t i = 0; i < sizeof paths / sizeof paths[0]; i++) {
        void *linker = dlopen(paths[i], RTLD_NOW);
        if (linker) return dlsym(linker, name);
    }
    return NULL;
}

static void *open_libdiag(void) {
    void *lib = dlopen(LIBDIAG, RTLD_NOW);
    if (lib) return lib;
    /* sphal namespace, where the platform exports vendor libraries. */
    struct android_namespace_t *(*exported)(const char *);
    void *found = linker_call("android_get_exported_namespace");
    if (found) {
        memcpy(&exported, &found, sizeof found);
        android_dlextinfo info;
        memset(&info, 0, sizeof info);
        info.library_namespace = exported("sphal");
        info.flags = ANDROID_DLEXT_USE_NAMESPACE;
        if (info.library_namespace) lib = android_dlopen_ext(LIBDIAG, RTLD_NOW, &info);
        if (lib) return lib;
    }
    /* A vendor search path, for libdiag builds needing VNDK-only libraries. */
    void (*update_path)(const char *);
    found = linker_call("android_update_LD_LIBRARY_PATH");
    if (found) {
        memcpy(&update_path, &found, sizeof found);
        char version[PROP_VALUE_MAX] = "", path[1024];
        __system_property_get("ro.vndk.version", version);
        size_t n = (size_t)snprintf(path, sizeof path,
            "/odm/lib64:/vendor/lib64:/odm/lib64/vndk:/odm/lib64/vndk-sp:/vendor/lib64/vndk:/vendor/lib64/vndk-sp");
        if (version[0] && !strchr(version, '/'))
            snprintf(path + n, sizeof path - n,
                     ":/apex/com.android.vndk.v%s/lib64:/system/lib64/vndk-%s:/system/lib64/vndk-sp-%s",
                     version, version, version);
        update_path(path);
        lib = dlopen(LIBDIAG, RTLD_NOW);
        if (!lib) update_path("");
    }
    return lib;
}

static int dci_client(int processor) {
    int wake = SIGCONT;
    uint16_t peripherals = 1 << 1; /* MPSS, the modem */
    int got = dci.client_open(&dci.client, &peripherals, processor, &wake);
    if (got != DCI_NO_ERROR)
        snprintf(dci.why, sizeof dci.why, "dci client refused on processor %d (%d)", processor, got);
    return got == DCI_NO_ERROR;
}

static int dci_modem_on(int processor) {
    uint16_t mask = 0;
    if (!dci.peripherals || dci.peripherals(processor, &mask) != DCI_NO_ERROR) return -1;
    return (mask & (1 << 1)) != 0;
}

static int dci_start(void) {
    void *lib = open_libdiag();
    if (!lib) {
        snprintf(dci.why, sizeof dci.why, "%s does not load", LIBDIAG);
        return 0;
    }
    const struct { const char *name; void *into; } wanted[] = {
        { "Diag_LSM_Init", &dci.init }, { "Diag_LSM_DeInit", &dci.deinit },
        { "diag_register_dci_client", &dci.client_open },
        { "diag_release_dci_client", &dci.client_close },
        { "diag_send_dci_async_req", &dci.send },
        { "diag_get_dci_support_list_proc", &dci.peripherals },
    };
    for (size_t i = 0; i < sizeof wanted / sizeof wanted[0]; i++) {
        void *found = dlsym(lib, wanted[i].name);
        memcpy(wanted[i].into, &found, sizeof found);
        if (!found && i < 5) {
            snprintf(dci.why, sizeof dci.why, "libdiag has no DCI functions");
            return 0;
        }
    }
    if (!dci.init(NULL)) {
        snprintf(dci.why, sizeof dci.why, "Diag_LSM_Init failed");
        return 0;
    }
    if (!dci_client(0)) { /* MSM: the SoC's own modem */
        dci.deinit();
        return 0;
    }
    if (dci_modem_on(0) == 0 && dci_modem_on(1) == 1) { /* external modem (MDM) */
        dci.client_close(&dci.client);
        if (!dci_client(1)) {
            dci.deinit();
            return 0;
        }
    }
    return dci.open = 1;
}

static void dci_stop(void) {
    if (!dci.open) return;
    dci.open = 0;
    dci.client_close(&dci.client);
    dci.deinit();
}

static pthread_mutex_t dci_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t dci_came = PTHREAD_COND_INITIALIZER;
static unsigned char dci_buf[8192];
static unsigned char *dci_into;
static int dci_room, dci_got;
static uintptr_t dci_sent, dci_awaited;

static void dci_answer(unsigned char *p, int len, void *data) {
    pthread_mutex_lock(&dci_lock);
    if (dci_awaited && dci_awaited == (uintptr_t)data && dci_got < 0) {
        if (len > dci_room) len = dci_room;
        if (len > 0) memcpy(dci_into, p, (size_t)len);
        dci_got = len < 0 ? 0 : len;
        pthread_cond_signal(&dci_came);
    }
    pthread_mutex_unlock(&dci_lock);
}

static int dci_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
    pthread_mutex_lock(&dci_lock);
    if (++dci_sent == 0) ++dci_sent;
    uintptr_t mine = dci_awaited = dci_sent;
    dci_into = rsp;
    dci_room = room;
    dci_got = -1;
    pthread_mutex_unlock(&dci_lock);
    int sent = dci.send(dci.client, (unsigned char *)req, n, dci_buf, (int)sizeof dci_buf, dci_answer, (void *)mine);
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 2;
    pthread_mutex_lock(&dci_lock);
    while (sent == DCI_NO_ERROR && dci_got < 0)
        if (pthread_cond_timedwait(&dci_came, &dci_lock, &until) != 0) break;
    int got = sent == DCI_NO_ERROR ? dci_got : -1;
    dci_awaited = 0;
    pthread_mutex_unlock(&dci_lock);
    return got;
}
#endif /* __ANDROID__ */

static int through_dci;

static int diag_cmd(const unsigned char *req, int n, unsigned char *rsp, int room) {
#ifdef __ANDROID__
    if (through_dci) return dci_cmd(req, n, rsp, room);
#endif
    return qrtr_cmd(req, n, rsp, room);
}

/* ── EFS2 read-only file access ─────────────────────────────────────────── */

enum { EFS_OPEN = 2, EFS_CLOSE = 3, EFS_READ = 4, EFS_STAT = 15 };

static unsigned char efs_rsp[8192];
static unsigned char efs_subsystem = 0x13;
static int efs_settled;

struct efs_req { unsigned char b[4 + 16 + EFS_PATH_MAX]; int n; };

static void req_begin(struct efs_req *q, int command) {
    q->b[0] = 0x4B; q->b[1] = efs_subsystem; q->b[2] = (unsigned char)command; q->b[3] = 0;
    q->n = 4;
}
static void req_u32(struct efs_req *q, uint32_t v) { memcpy(q->b + q->n, &v, 4); q->n += 4; }
static void req_text(struct efs_req *q, const char *s) {
    size_t n = strlen(s) + 1;
    memcpy(q->b + q->n, s, n);
    q->n += (int)n;
}
static int32_t rsp_i32(int at) { int32_t v; memcpy(&v, efs_rsp + at, 4); return v; }

static int efs_answered(const struct efs_req *q, int n) {
    return n >= 4 && efs_rsp[0] == 0x4B && efs_rsp[1] == q->b[1] && efs_rsp[2] == q->b[2];
}

/* Some modems put EFS on subsystem 0x3E instead of 0x13; detected on the first command. */
static int efs_ask(struct efs_req *q) {
    q->b[1] = efs_subsystem;
    int n = diag_cmd(q->b, q->n, efs_rsp, (int)sizeof efs_rsp);
    if (efs_answered(q, n)) { efs_settled = 1; return n; }
    if (efs_settled) return -1;
    q->b[1] = efs_subsystem == 0x13 ? 0x3E : 0x13;
    n = diag_cmd(q->b, q->n, efs_rsp, (int)sizeof efs_rsp);
    if (!efs_answered(q, n)) return -1;
    efs_subsystem = q->b[1];
    efs_settled = 1;
    return n;
}

/* 0 on success, else the modem's errno; -1 when the modem did not answer. */
static int efs_stat_size(const char *path, int *size) {
    struct efs_req q;
    req_begin(&q, EFS_STAT);
    req_text(&q, path);
    int n = efs_ask(&q);
    if (n >= 8 && rsp_i32(4)) return rsp_i32(4);
    if (n < 32) return -1;
    *size = rsp_i32(12);
    return 0;
}

static int efs_read(const char *path, unsigned char *data, int max, int *got) {
    struct efs_req q;
    req_begin(&q, EFS_OPEN);
    req_u32(&q, 0); /* O_RDONLY */
    req_u32(&q, 0);
    req_text(&q, path);
    if (efs_ask(&q) < 12) return -1;
    int32_t file = rsp_i32(4);
    if (file < 0) return rsp_i32(8) ? rsp_i32(8) : -1;

    int err = 0;
    *got = 0;
    while (*got < max) {
        int32_t want = max - *got < EFS_CHUNK ? max - *got : EFS_CHUNK;
        req_begin(&q, EFS_READ);
        req_u32(&q, (uint32_t)file);
        req_u32(&q, (uint32_t)want);
        req_u32(&q, (uint32_t)*got);
        int n = efs_ask(&q);
        if (n < 20) { err = -1; break; }
        if (rsp_i32(16)) { err = rsp_i32(16); break; }
        int32_t bytes = rsp_i32(12);
        if (bytes <= 0) break;
        if (bytes > n - 20) bytes = n - 20;
        if (bytes > want) bytes = want;
        if (bytes <= 0) { err = -1; break; }
        memcpy(data + *got, efs_rsp + 20, (size_t)bytes);
        *got += bytes;
    }
    req_begin(&q, EFS_CLOSE);
    req_u32(&q, (uint32_t)file);
    efs_ask(&q);
    return err;
}

/* ── Command loop ───────────────────────────────────────────────────────── */

static FILE *out;

static int readable(const char *path) {
    return !strncmp(path, "/rfc/", 5) && strlen(path) < EFS_PATH_MAX &&
           !strstr(path, "..") && !strstr(path, "//");
}

static void fail(int err, const char *what) {
    fprintf(out, "err %d %s\n", err < 0 ? 0 : err, err < 0 ? "no answer from the modem" : what);
}

static void do_stat(const char *path) {
    int size = 0;
    int err = readable(path) ? efs_stat_size(path, &size) : EACCES;
    if (err == EFS_ENOENT) fprintf(out, "none\n");
    else if (err) fail(err, "stat");
    else fprintf(out, "ok %d\n", size);
}

static void do_read(const char *path) {
    static unsigned char data[FILE_MAX];
    int got = 0;
    int err = readable(path) ? efs_read(path, data, (int)sizeof data, &got) : EACCES;
    if (err == EFS_ENOENT) { fprintf(out, "none\n"); return; }
    if (err) { fail(err, "read"); return; }
    fputs("ok ", out);
    for (int i = 0; i < got; i++) fprintf(out, "%02x", data[i]);
    fputc('\n', out);
}

static void serve(char *line) {
    char *rest = line, *word[2] = { NULL, NULL };
    for (int i = 0; i < 2 && (word[i] = strsep(&rest, " ")) != NULL; i++) { }
    const char *command = word[0] ? word[0] : "";
    const char *path = word[1] ? word[1] : "";
    if (!strcmp(command, "hello")) fprintf(out, "ok 1 %s\n", through_dci ? "dci" : "qrtr");
    else if (!strcmp(command, "stat")) do_stat(path);
    else if (!strcmp(command, "read")) do_read(path);
    else fail(EINVAL, "unknown command");
    fflush(out);
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    out = fdopen(dup(STDOUT_FILENO), "w");
    if (!out) return 1;
    dup2(STDERR_FILENO, STDOUT_FILENO); /* libdiag prints; keep stdout for the protocol */

    int skip_dci = argc > 1 && !strcmp(argv[1], "qrtr");
#ifdef __ANDROID__
    through_dci = !skip_dci && dci_start();
#else
    (void)skip_dci;
#endif
    if (!through_dci && !qrtr_find()) {
#ifdef __ANDROID__
        fprintf(out, "err 0 no way to the modem's DIAG commands (dci: %s; qrtr: %s)\n",
                skip_dci ? "skipped" : dci.why, qrtr_why);
#else
        fprintf(out, "err 0 no way to the modem's DIAG commands (qrtr: %s)\n", qrtr_why);
#endif
        fflush(out);
        return 1;
    }

    char *line = NULL;
    size_t room = 0;
    for (ssize_t n; (n = getline(&line, &room, stdin)) > 0;) {
        if (line[n - 1] == '\n') line[--n] = 0;
        serve(line);
    }
#ifdef __ANDROID__
    if (through_dci) dci_stop();
#endif
    qrtr_lost();
    return 0;
}

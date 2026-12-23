package app.rfcard.viewer

import android.content.Context
import app.rfcard.viewer.core.PhonePaths
import java.io.Closeable
import java.io.File
import java.io.IOException

/** Runs a shell script as root and returns its stdout. Throws [IOException] without root. */
internal fun rootShell(script: String): String {
    val process = try {
        ProcessBuilder("su", "-c", script).redirectErrorStream(false).start()
    } catch (e: IOException) {
        throw IOException("su not found; this phone may not be rooted", e)
    }
    process.outputStream.close()
    val err = StringBuffer()
    val errReader = Thread { runCatching { process.errorStream.bufferedReader().forEachLine { err.append(it).append('\n') } } }
    errReader.isDaemon = true
    errReader.start()
    val out = process.inputStream.bufferedReader().readText()
    val code = process.waitFor()
    errReader.join(2_000)
    if (code != 0 && out.isBlank()) {
        throw IOException("root command failed (exit $code)${if (err.isNotBlank()) ": ${err.trim().take(200)}" else ""}")
    }
    return out
}

/** True when `su` grants uid 0. Blocking; call off the main thread. */
internal fun hasRoot(): Boolean = runCatching { rootShell("id -u").trim() == "0" }.getOrDefault(false)

/** Card file paths on this phone: modern first, legacy when there are no modern cards. */
internal fun listCardPaths(): Pair<List<String>, List<String>> {
    val modern = rootShell(PhonePaths.modernListScript()).lineSequence()
        .map { it.trim() }.filter { PhonePaths.modernIdOf(it) != null }.distinct().toList()
    val legacy = rootShell(PhonePaths.legacyListScript()).lineSequence()
        .map { it.trim() }.filter { PhonePaths.legacyIdOf(it) != null }.distinct().toList()
    return modern to legacy
}

/** Reads card files as root, as "path base64" lines. */
internal fun readCardFiles(paths: List<String>): Map<String, ByteArray> =
    PhonePaths.parseDump(rootShell(PhonePaths.readScript(paths)))

/**
 * A session with the read-only root helper (helper/viewer-helper.c), started through `su`
 * and spoken to on stdin/stdout, one line each way. It can only read files under /rfc/
 * in the modem's EFS (the RF scan and any override pair); it has no write command.
 */
internal class ModemHelper private constructor(private val process: Process) : Closeable {
    private val input = process.inputStream.bufferedReader()
    private val output = process.outputStream

    /** The whole of an EFS [path]; null when it is not there. */
    fun read(path: String): ByteArray? = ask("read $path")?.let(::fromHex)

    fun stat(path: String): Int? = ask("stat $path")?.toIntOrNull()

    @Synchronized
    private fun ask(line: String): String? {
        val reply = try {
            output.write((line + "\n").toByteArray())
            output.flush()
            input.readLine()
        } catch (e: IOException) {
            throw IOException("helper did not respond", e)
        } ?: throw IOException("helper did not respond")
        return when {
            reply == "ok" -> ""
            reply.startsWith("ok ") -> reply.substring(3)
            reply == "none" -> null
            reply.startsWith("err ") -> throw IOException(reply.substring(4))
            else -> throw IOException("unrecognized helper reply: ${reply.take(80)}")
        }
    }

    override fun close() {
        runCatching { output.close() }
        runCatching { input.close() }
        if (!process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) process.destroy()
    }

    companion object {
        private const val ASSET = "viewer-helper"

        /** Starts the helper. Throws [IOException] without root or a way to the modem. Blocking. */
        fun open(context: Context): ModemHelper {
            val binary = install(context)
            val process = try {
                ProcessBuilder("su", "-c", "'${binary.absolutePath}' 2>/dev/null").start()
            } catch (e: IOException) {
                throw IOException("su not found; this phone may not be rooted", e)
            }
            val helper = ModemHelper(process)
            try {
                helper.ask("hello")
                return helper
            } catch (e: IOException) {
                helper.close()
                throw e
            }
        }

        /** Copies the helper out of the APK, once per installed version. */
        @Synchronized
        private fun install(context: Context): File {
            val installed = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            val binary = File(context.filesDir, "$ASSET-$installed")
            if (!binary.canExecute()) {
                context.filesDir.listFiles { file -> file.name.startsWith(ASSET) }?.forEach { it.delete() }
                val fresh = File(context.filesDir, "$ASSET.new")
                context.assets.open(ASSET).use { from -> fresh.outputStream().use { from.copyTo(it) } }
                fresh.setExecutable(true, false)
                if (!fresh.renameTo(binary)) throw IOException("could not install helper")
            }
            return binary
        }

        private fun fromHex(text: String): ByteArray {
            require(text.length % 2 == 0) { "odd hex from helper" }
            return ByteArray(text.length / 2) { i ->
                val hi = Character.digit(text[2 * i], 16)
                val lo = Character.digit(text[2 * i + 1], 16)
                require(hi >= 0 && lo >= 0) { "bad hex from helper" }
                ((hi shl 4) or lo).toByte()
            }
        }
    }
}

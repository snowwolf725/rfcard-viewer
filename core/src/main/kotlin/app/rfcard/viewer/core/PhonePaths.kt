package app.rfcard.viewer.core

/**
 * Where card files live in the mounted modem firmware, and how their names map to card ids.
 * Modern cards: `image/modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_XXXX_0_0.mbn`
 * (some phones add a version: `rf_config_XXXX_0_0_VVVV.mbn`).
 * Legacy SM8650 cards: `image/modem_pr/so/<hwid>_<x>_<y>.mbn`.
 * The mount is usually /vendor/firmware_mnt; some Xiaomi phones use /vendor/modem_firmware.
 */
object PhonePaths {
    val FIRMWARE_ROOTS = listOf("/vendor/firmware_mnt", "/vendor/modem_firmware")
    const val MODERN_DIR = "image/modem_pr/mcfg/configs/mcfg_ddr/rf"
    const val LEGACY_DIR = "image/modem_pr/so"

    private val MODERN_FILE = Regex("""(?:^|/)rf_config_(\d{4})_0_0(?:_(\d{4}))?\.mbn$""")
    private val LEGACY_FILE = Regex("""(?:^|/)(\d+_[0-9a-fA-F]+_[0-9a-fA-F]+)\.mbn$""")

    fun modernIdOf(path: String): String? = MODERN_FILE.find(path.trim())?.groupValues?.get(1)

    fun modernVersionOf(path: String): String? = MODERN_FILE.find(path.trim())?.groupValues?.get(2)

    fun legacyIdOf(path: String): String? {
        val trimmed = path.trim()
        if (trimmed.substringBeforeLast('/', "").substringAfterLast('/') != "so") return null
        return LEGACY_FILE.find(trimmed)?.groupValues?.get(1)
    }

    /** Shell script (run as root) listing modern card files, one path per line. */
    fun modernListScript(): String = listScript(MODERN_DIR, "rf_config_*_0_0*.mbn", "-name 'rf_config_*_0_0*.mbn'")

    /** Shell script (run as root) listing legacy card files, one path per line. */
    fun legacyListScript(): String = listScript(LEGACY_DIR, "*.mbn", "-path '*/modem_pr/so/*.mbn'")

    private fun listScript(dir: String, names: String, test: String): String {
        val found = "found=\$(ls ${FIRMWARE_ROOTS.joinToString(" ") { "$it/$dir/$names" }} 2>/dev/null)"
        // `; true`: a missing directory (legacy phones have no modern card dir, and vice versa)
        // makes ls/find exit non-zero with empty output, which must read as "no cards", not failure.
        return "$found; if [ -n \"\$found\" ]; then echo \"\$found\"; else find ${FIRMWARE_ROOTS.joinToString(" ")} $test 2>/dev/null; fi; true"
    }

    /** Shell script (run as root) printing each file as a "path base64" line. */
    fun readScript(paths: Collection<String>): String {
        paths.forEach {
            require((modernIdOf(it) != null || legacyIdOf(it) != null) && '\'' !in it) { "not an RF card path: $it" }
        }
        return paths.joinToString("\n") { "echo \"$it \$(base64 -w0 '$it')\"" }
    }

    /** "path base64" lines → path to bytes. Empty or undecodable lines are skipped. */
    fun parseDump(text: String): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        for (line in text.lineSequence()) {
            val space = line.indexOf(' ')
            if (space <= 0) continue
            val encoded = line.substring(space + 1).trim()
            if (encoded.isEmpty()) continue
            val bytes = runCatching { java.util.Base64.getDecoder().decode(encoded) }.getOrNull() ?: continue
            out[line.substring(0, space)] = bytes
        }
        return out
    }

    /** EFS override paths for a modern card; both must exist for the modem to use them. */
    fun efsResPath(card: String) = "/rfc/${card}_0_res.dat"
    fun efsCmnPath(card: String) = "/rfc/${card}_0_cmn.dat"
}

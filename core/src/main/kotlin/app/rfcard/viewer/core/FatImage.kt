package app.rfcard.viewer.core

/**
 * A modem partition image (`modem.img`): a FAT12/16/32 filesystem whose `image/modem_pr/`
 * tree holds the same RF card files the firmware partition mounts at `/vendor/firmware_mnt`.
 * Reads go through [Reader] so a several-hundred-MB image is never loaded whole.
 */
object FatImage {
    /** Random-access byte source (a file channel on Android, a byte array in tests). */
    interface Reader {
        val size: Long
        fun readAt(offset: Long, length: Int): ByteArray
    }

    /** One extracted card file: its path inside the image and its bytes. */
    class CardFile(val path: String, val bytes: ByteArray)

    private class DirEntry(val name: String, val isDir: Boolean, val cluster: Long, val size: Long)

    /**
     * Every RF card file under `image/modem_pr/` (legacy so cards and modern
     * `mcfg/configs/mcfg_ddr/rf/rf_config_*.mbn`), or empty when the image has none.
     * Throws when [reader] is not a FAT filesystem.
     */
    fun extractCards(reader: Reader): List<CardFile> {
        val fat = Fat(reader)
        val modemPr = fat.findDir(listOf("image", "modem_pr"))
            ?: fat.findDir(listOf("modem_pr"))
            ?: return emptyList()
        val out = ArrayList<CardFile>()
        fat.walk(modemPr, "image/modem_pr") { path, entry ->
            val name = entry.name.lowercase()
            val legacy = PhonePaths.legacyIdOf(path) != null
            val modern = path.contains("/mcfg_ddr/rf/") && PhonePaths.modernIdOf(entry.name) != null
            if ((legacy || modern) && name.endsWith(".mbn")) {
                out += CardFile(path, fat.readFile(entry))
            }
        }
        return out
    }

    private class Fat(private val reader: Reader) {
        private val bytesPerSector: Int
        private val sectorsPerCluster: Int
        private val fatOffset: Long
        private val fatSize: Long
        private val fat32: Boolean
        private val rootDirOffset: Long // FAT12/16 fixed root directory
        private val rootDirBytes: Long
        private val rootCluster: Long // FAT32
        private val dataOffset: Long
        private val clusterBytes: Long

        init {
            val boot = reader.readAt(0, 512)
            require(boot.size >= 512 && boot[510] == 0x55.toByte() && boot[511] == 0xAA.toByte()) {
                "not a FAT image (no boot signature)"
            }
            bytesPerSector = boot.u16le(11)
            sectorsPerCluster = boot[13].toInt() and 0xFF
            val reserved = boot.u16le(14)
            val fats = boot[16].toInt() and 0xFF
            val rootEntries = boot.u16le(17)
            val fatSize16 = boot.u16le(22)
            val fatSize32 = boot.u32le(36)
            require(bytesPerSector in intArrayOf(512, 1024, 2048, 4096) && sectorsPerCluster > 0 &&
                reserved > 0 && fats > 0) { "not a FAT image (bad BPB)" }
            fat32 = fatSize16 == 0
            fatOffset = reserved.toLong() * bytesPerSector
            fatSize = (if (fat32) fatSize32 else fatSize16.toLong()) * bytesPerSector
            rootDirOffset = fatOffset + fats * fatSize
            rootDirBytes = rootEntries.toLong() * 32
            rootCluster = if (fat32) boot.u32le(44) else 0
            dataOffset = rootDirOffset + rootDirBytes
            clusterBytes = bytesPerSector.toLong() * sectorsPerCluster
        }

        private fun clusterOffset(cluster: Long): Long = dataOffset + (cluster - 2) * clusterBytes

        private fun nextCluster(cluster: Long): Long {
            return if (fat32) {
                reader.readAt(fatOffset + cluster * 4, 4).u32le(0) and 0x0FFFFFFF
            } else {
                // FAT12 vs FAT16 by cluster count would need the volume size; modem images are
                // FAT16 in practice, and FAT12 volumes are far too small to hold one.
                reader.readAt(fatOffset + cluster * 2, 2).u16le(0).toLong()
            }
        }

        private fun endOfChain(cluster: Long): Boolean =
            if (fat32) cluster >= 0x0FFFFFF8 else cluster >= 0xFFF8

        private fun readChain(firstCluster: Long, size: Long = Long.MAX_VALUE): ByteArray {
            val out = ArrayList<ByteArray>()
            var cluster = firstCluster
            var remaining = size
            var guard = 0
            while (cluster >= 2 && !endOfChain(cluster) && remaining > 0 && guard++ < 1_000_000) {
                val want = minOf(clusterBytes, remaining).toInt()
                out += reader.readAt(clusterOffset(cluster), want)
                remaining -= want
                cluster = nextCluster(cluster)
            }
            val total = out.sumOf { it.size }
            val bytes = ByteArray(total)
            var at = 0
            for (chunk in out) {
                chunk.copyInto(bytes, at)
                at += chunk.size
            }
            return bytes
        }

        fun readFile(entry: DirEntry): ByteArray = readChain(entry.cluster, entry.size)

        private fun entries(raw: ByteArray): List<DirEntry> {
            val out = ArrayList<DirEntry>()
            var lfn = ""
            var at = 0
            while (at + 32 <= raw.size) {
                val e = raw.copyOfRange(at, at + 32)
                at += 32
                if (e[0] == 0.toByte()) break
                if (e[0] == 0xE5.toByte()) {
                    lfn = ""
                    continue
                }
                val attr = e[11].toInt() and 0xFF
                if (attr == 0x0F) {
                    val part = (e.copyOfRange(1, 11) + e.copyOfRange(14, 26) + e.copyOfRange(28, 32))
                        .toString(Charsets.UTF_16LE)
                        .substringBefore('￿').trimEnd('\u0000')
                    lfn = part + lfn
                    continue
                }
                val short = e.copyOfRange(0, 8).toString(Charsets.US_ASCII).trim() +
                    e.copyOfRange(8, 11).toString(Charsets.US_ASCII).trim()
                        .let { if (it.isEmpty()) "" else ".$it" }
                val name = lfn.ifEmpty { short }
                lfn = ""
                if (name == "." || name == "..") continue
                val cluster = (e.u16le(20).toLong() shl 16) or e.u16le(26).toLong()
                out += DirEntry(name, attr and 0x10 != 0, cluster, e.u32le(28))
            }
            return out
        }

        private fun dirEntries(cluster: Long): List<DirEntry> =
            if (cluster == 0L && !fat32) {
                entries(reader.readAt(rootDirOffset, rootDirBytes.toInt()))
            } else {
                entries(readChain(cluster))
            }

        /** The directory entry for [path] from the root, or null. Root itself is cluster 0/2. */
        fun findDir(path: List<String>): DirEntry? {
            var cluster = if (fat32) rootCluster else 0L
            var found: DirEntry? = null
            for (part in path) {
                found = dirEntries(cluster).firstOrNull { it.isDir && it.name.equals(part, ignoreCase = true) }
                    ?: return null
                cluster = found.cluster
            }
            return found
        }

        fun walk(dir: DirEntry, path: String, visit: (String, DirEntry) -> Unit) {
            for (entry in dirEntries(dir.cluster)) {
                val childPath = "$path/${entry.name}"
                if (entry.isDir) walk(entry, childPath, visit) else visit(childPath, entry)
            }
        }
    }
}

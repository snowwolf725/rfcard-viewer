package app.rfcard.viewer.core

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * Modern RF cards (`rf_config_XXXX_0_0.mbn`): an ELF32 container whose MCFG load segment holds
 * Large-EFS items; `/rfc/XXXX_0_res.dat` carries the declared combos. A DAT is
 * `07 <meta> <raw_size:u32> <zlib>` inside the MBN and `07 <raw_size:u32> <zlib>` in modem EFS.
 *
 * Inside the decompressed res (schema-less protobuf), field 7 is the RRC declaration:
 *  - 7.3 / 7.7: packed 50-byte LTE CA records and their count;
 *  - 7.1: shared 12-byte band groups for EN-DC and NR-CA;
 *  - EN-DC references/count/index/offsets/properties: 7.5 / 7.9 / 7.14 / 7.15 / 7.16;
 *  - NR-CA the same at 7.4 / 7.8 / 7.11 / 7.12 / 7.13.
 */
object ModernCard {
    private const val PT_LOAD = 1L
    private const val LARGE_EFS = 27

    /** True when [blob] is an ELF32 with an MCFG load segment. */
    fun looksLike(blob: ByteArray): Boolean = runCatching { mcfgSegment(blob); true }.getOrDefault(false)

    /** Parses a whole card MBN. */
    fun parse(id: String, blob: ByteArray, source: String): RfCard {
        val dats = largeEfsItems(mcfgSegment(blob))
        val res = dats.entries.firstOrNull { it.key.endsWith("_res.dat") }?.value
            ?: throw IllegalArgumentException("no *_res.dat Large-EFS item in MBN")
        return RfCard(id, CardKind.MODERN, combosFromRes(decompressDat(res, inMbn = true)), source)
    }

    /** Parses a res.dat read from modem EFS (the override pair), in EFS layout. */
    fun parseEfsRes(id: String, dat: ByteArray, source: String): RfCard =
        RfCard(id, CardKind.MODERN, combosFromRes(decompressDat(dat, inMbn = false)), source)

    /** All combos declared in a decompressed res. */
    fun combosFromRes(raw: ByteArray): List<Combo> {
        val rrc = protobufFields(raw).field(7)?.valueBytes
            ?: throw IllegalArgumentException("res has no field 7 (RRC)")
        val fields = protobufFields(rrc)
        val out = ArrayList<Combo>()

        fields.field(3)?.let { out += LteRecord.parseAll(it.valueBytes) }
        out += fiveGCombos(fields, ComboKind.ENDC, refs = 5, count = 9, index = 14, offsets = 15, props = 16)
        out += fiveGCombos(fields, ComboKind.NRCA, refs = 4, count = 8, index = 11, offsets = 12, props = 13)
        return out
    }

    // ── EN-DC / NR-CA ────────────────────────────────────────────────────────

    /** Band-group bit fields: (32-bit word, shift, width) inside the 12-byte group. */
    private fun bgField(bg: ByteArray, word: Int, shift: Int, width: Int): Int =
        ((bg.u32le(4 * word) shr shift) and ((1L shl width) - 1)).toInt()

    private fun bandGroupComponent(bg: ByteArray): Component = Component(
        band = bgField(bg, 0, 2, 9),
        nr = bgField(bg, 0, 0, 2) == 2,
        dlClass = bgField(bg, 0, 11, 5),
        dlAnt = bgField(bg, 1, 7, 7),
        ulClass = bgField(bg, 0, 23, 5),
        ulAnt = bgField(bg, 1, 14, 7),
    )

    private fun fiveGCombos(
        fields: List<ProtoField>,
        kind: ComboKind,
        refs: Int,
        count: Int,
        index: Int,
        offsets: Int,
        props: Int,
    ): List<Combo> {
        val refBytes = fields.field(refs)?.valueBytes ?: return emptyList()
        val total = fields.field(count)?.varint?.toInt() ?: return emptyList()
        if (total == 0) return emptyList()
        val groups = fields.field(1)?.valueBytes ?: return emptyList()
        val indexBytes = fields.field(index)?.valueBytes ?: return emptyList()
        val offsetList = packedVarints(fields.field(offsets)?.valueBytes ?: ByteArray(0))
        val propBytes = fields.field(props)?.valueBytes ?: return emptyList()

        val groupIndex = (0 until indexBytes.size / 2).map { indexBytes.u16le(it * 2) }
        fun group(i: Int): ByteArray {
            require(i * 12 + 12 <= groups.size) { "band group $i out of range" }
            return groups.copyOfRange(i * 12, i * 12 + 12)
        }
        fun numBands(propIndex: Int): Int {
            val at = propIndex * 12
            require(at + 3 <= propBytes.size) { "property $propIndex out of range" }
            val bits = (propBytes[at].toInt() and 0xFF) or
                ((propBytes[at + 1].toInt() and 0xFF) shl 8) or
                ((propBytes[at + 2].toInt() and 0xFF) shl 16)
            return (bits shr 16) and 0x3F
        }

        return (0 until total).map { k ->
            val segmentIndex = refBytes.u16le(k * 4)
            val propIndex = refBytes.u16le(k * 4 + 2)
            val n = numBands(propIndex)
            val start = offsetList.getOrElse(n - 1) { 0 } + n * segmentIndex
            val components = (0 until n).map { bandGroupComponent(group(groupIndex[start + it])) }
            val name = when (kind) {
                ComboKind.ENDC -> {
                    val lte = components.filter { !it.nr }.sortedByDescending { it.band }
                    val nr = components.filter { it.nr }.sortedByDescending { it.band }
                    lte.joinToString("-") { it.label } + "+" + nr.joinToString("-") { it.label }
                }
                else -> components
                    .sortedWith(compareByDescending<Component> { it.band }.thenByDescending { it.dlClass })
                    .joinToString("-") { it.label }
            }
            Combo(kind, name, components)
        }
    }

    // ── MBN container ────────────────────────────────────────────────────────

    private fun mcfgSegment(blob: ByteArray): ByteArray {
        require(blob.size >= 52 && blob[0] == 0x7F.toByte() && blob[1] == 'E'.code.toByte() &&
            blob[2] == 'L'.code.toByte() && blob[3] == 'F'.code.toByte() && blob[4] == 1.toByte()) {
            "not an ELF32 file"
        }
        val phoff = blob.u32le(28).toInt()
        val phentsize = blob.u16le(42)
        val phnum = blob.u16le(44)
        for (i in 0 until phnum) {
            val ph = phoff + i * phentsize
            require(ph + 32 <= blob.size) { "program header out of bounds" }
            if (blob.u32le(ph) != PT_LOAD) continue
            val offset = blob.u32le(ph + 4).toInt()
            val filesz = blob.u32le(ph + 16)
            if (offset + 4 <= blob.size && String(blob, offset, 4, Charsets.US_ASCII) == "MCFG") {
                return blob.copyOfRange(offset, minOf(offset + filesz, blob.size.toLong()).toInt())
            }
        }
        throw IllegalArgumentException("MCFG load segment not found")
    }

    /** Large-EFS path → data, from an MCFG segment. */
    private fun largeEfsItems(segment: ByteArray): Map<String, ByteArray> {
        require(segment.size >= 20 && String(segment, 0, 4, Charsets.US_ASCII) == "MCFG") { "invalid MCFG segment" }
        val count = segment.u32le(8)
        val versionSize = segment.u16le(18)
        var pos = 20 + versionSize
        val out = LinkedHashMap<String, ByteArray>()
        var parsed = 0L
        while (parsed < count - 1) {
            require(pos + 5 <= segment.size) { "truncated MCFG item" }
            val length = segment.u32le(pos).toInt()
            val type = segment[pos + 4].toInt() and 0xFF
            require(length >= 8 && pos + length <= segment.size) { "invalid MCFG item length" }
            if (type == LARGE_EFS) {
                val raw = segment.copyOfRange(pos, pos + length)
                require(raw.u16le(8) == 1) { "invalid Large-EFS path header" }
                val pathLen = raw.u16le(10)
                val path = String(raw, 12, minOf(pathLen, raw.size - 12), Charsets.UTF_8).trimEnd('\u0000')
                val dataHeader = 12 + pathLen
                require(dataHeader + 6 <= raw.size && raw.u16le(dataHeader) == 2) { "invalid Large-EFS data header" }
                val dataLen = raw.u32le(dataHeader + 2).toInt()
                require(dataHeader + 6 + dataLen == length) { "Large-EFS data length mismatch" }
                out[path] = raw.copyOfRange(dataHeader + 6, raw.size)
            }
            pos += length
            parsed++
        }
        return out
    }

    /** DAT → decompressed bytes, verifying the recorded raw size. */
    private fun decompressDat(dat: ByteArray, inMbn: Boolean): ByteArray {
        require(dat.isNotEmpty() && dat[0] == 0x07.toByte()) { "DAT does not start with 0x07" }
        val sizeAt = if (inMbn) 2 else 1
        val zlibAt = if (inMbn) 6 else 5
        require(dat.size > zlibAt) { "DAT too short" }
        val rawSize = dat.u32le(sizeAt)
        val inflater = Inflater()
        inflater.setInput(dat, zlibAt, dat.size - zlibAt)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (!inflater.finished()) {
            val n = inflater.inflate(buffer)
            if (n == 0) break
            out.write(buffer, 0, n)
        }
        inflater.end()
        val raw = out.toByteArray()
        require(raw.size.toLong() == rawSize) { "DAT size field $rawSize != decompressed ${raw.size}" }
        return raw
    }
}

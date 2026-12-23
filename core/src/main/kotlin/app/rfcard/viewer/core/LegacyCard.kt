package app.rfcard.viewer.core

/**
 * SM8650-era RF cards: ELF32 Hexagon shared objects (`modem_pr/so/<hwid>_<x>_<y>.mbn`) the modem
 * fetches over TFTP. Combo tables are C arrays located through the dynamic symbol table:
 * a descriptor symbol points at {u16 count, ...} and the array symbol names the records.
 * LTE CA records are 50 bytes. EN-DC (`lte_nr5g`) and NR-CA (`nr5g`) records are 40 bytes:
 * u16 indexes into the `NR_band_group_table` (12-byte entries; code = band*4 + direction,
 * direction 2 = NR component, 1 = LTE component), terminated by 0xFFFF. The entry's first
 * word uses the modern band-group bitfield layout, so the DL bandwidth class is bits 11–15
 * (verified on 9 legacy cards: every value is 1/2/3 = A/B/C; UL class bits 23–27 are all 0,
 * so only the DL class is shown, e.g. "41A-3A+n78A", "n78A-n28A").
 */
object LegacyCard {
    private const val PT_LOAD = 1L
    private const val PT_DYNAMIC = 2L
    private const val DT_NULL = 0L
    private const val DT_STRTAB = 5L
    private const val DT_SYMTAB = 6L
    private const val DT_STRSZ = 10L
    private const val DT_SYMENT = 11L
    private const val PHDR_SIZE = 32
    private const val SYM_SIZE = 16
    private const val DESCRIPTOR_SUFFIX = "_lte_combos_info_table_sub_cap_high"
    private const val ARRAY_SUFFIX = "_lte_info_per_band_sub_cap_high"

    private class Segment(val type: Long, val offset: Long, val vaddr: Long, val filesz: Long)

    private class Symbol(val name: String, val value: Long, val size: Long)

    /** True when [blob] looks like a legacy card (ELF32 with the LTE array symbol). */
    fun looksLike(blob: ByteArray): Boolean = runCatching { symbols(blob).any { it.name.endsWith(ARRAY_SUFFIX) } }
        .getOrDefault(false)

    fun parse(id: String, blob: ByteArray, source: String): RfCard {
        val segments = segments(blob)
        val symbols = symbols(blob, segments)
        val descriptor = symbols.singleOrNull { it.name.endsWith(DESCRIPTOR_SUFFIX) }
            ?: throw IllegalArgumentException("no LTE descriptor symbol")
        val array = symbols.singleOrNull { it.name.endsWith(ARRAY_SUFFIX) }
            ?: throw IllegalArgumentException("no LTE array symbol")

        val descriptorAt = vaToOffset(segments, descriptor.value, 8)
        val count = blob.u16le(descriptorAt)
        val arrayVa = blob.u32le(descriptorAt + 4)
        require(arrayVa == array.value) { "descriptor and array symbol disagree on the array address" }
        require(array.size == count.toLong() * LteRecord.SIZE) {
            "array symbol size ${array.size} does not match $count records"
        }
        val arrayAt = vaToOffset(segments, arrayVa, array.size)
        val combos = (0 until count).map { i ->
            LteRecord.parse(blob.copyOfRange(arrayAt + i * LteRecord.SIZE, arrayAt + (i + 1) * LteRecord.SIZE))
        }.toMutableList()
        combos += parse5g(blob, segments, symbols, "lte_nr5g", ComboKind.ENDC)
        combos += parse5g(blob, segments, symbols, "nr5g", ComboKind.NRCA)
        return RfCard(id, CardKind.LEGACY, combos, source)
    }

    /** EN-DC / NR-CA table (`<tag>_combos_info_table` + `<tag>_info_per_band`), or empty when absent. */
    private fun parse5g(
        blob: ByteArray,
        segments: List<Segment>,
        symbols: List<Symbol>,
        tag: String,
        kind: ComboKind,
    ): List<Combo> {
        // "nr5g" is also a suffix of "lte_nr5g"/"nr5g_nr5g", so anchor the tag after "_ag_".
        val descriptor = symbols.singleOrNull { it.name.contains("_ag_${tag}_combos_info_table_sub_cap_high") }
            ?: return emptyList()
        val array = symbols.singleOrNull { it.name.contains("_ag_${tag}_info_per_band_sub_cap_high") }
            ?: return emptyList()
        val groups = symbols.singleOrNull { it.name.endsWith("_NR_band_group_table") } ?: return emptyList()
        val count = blob.u16le(vaToOffset(segments, descriptor.value, 2))
        if (count == 0 || array.size != count.toLong() * 40) return emptyList()
        val groupsAt = vaToOffset(segments, groups.value, groups.size)
        val groupCount = (groups.size / 12).toInt()
        val arrayAt = vaToOffset(segments, array.value, array.size)
        return (0 until count).mapNotNull { i ->
            val at = arrayAt + i * 40
            val components = ArrayList<Component>()
            for (slot in 0 until 12) {
                val index = blob.u16le(at + slot * 2)
                if (index == 0xFFFF) break
                if (index >= groupCount) return@mapNotNull null
                val code = blob.u16le(groupsAt + index * 12)
                val nr = kind == ComboKind.NRCA || code % 4 == 2
                components += Component(
                    band = (code and 0x7FF) / 4,
                    nr = nr,
                    dlClass = (code shr 11) and 0x1F,
                    dlAnt = index,
                    ulClass = 0,
                    ulAnt = 0,
                )
            }
            if (components.isEmpty()) return@mapNotNull null
            val lte = components.filter { !it.nr }
                .sortedWith(compareByDescending<Component> { it.band }.thenByDescending { it.dlClass })
            val nrc = components.filter { it.nr }
                .sortedWith(compareByDescending<Component> { it.band }.thenByDescending { it.dlClass })
            val name = when {
                lte.isNotEmpty() && nrc.isNotEmpty() ->
                    lte.joinToString("-") { it.label } + "+" + nrc.joinToString("-") { it.label }
                else -> (lte + nrc).joinToString("-") { it.label }
            }
            Combo(kind, name, components)
        }
    }

    private fun segments(blob: ByteArray): List<Segment> {
        require(blob.size >= 52 && blob[0] == 0x7F.toByte() && blob[1] == 'E'.code.toByte() &&
            blob[2] == 'L'.code.toByte() && blob[3] == 'F'.code.toByte() && blob[4] == 1.toByte()) {
            "not an ELF32 file"
        }
        val phoff = blob.u32le(28).toInt()
        val phentsize = blob.u16le(42)
        val phnum = blob.u16le(44)
        require(phentsize == PHDR_SIZE) { "unexpected program header size $phentsize" }
        return (0 until phnum).map { i ->
            val at = phoff + i * PHDR_SIZE
            Segment(
                type = blob.u32le(at),
                offset = blob.u32le(at + 4),
                vaddr = blob.u32le(at + 8),
                filesz = blob.u32le(at + 16),
            )
        }
    }

    private fun vaToOffset(segments: List<Segment>, va: Long, size: Long): Int {
        for (s in segments) {
            if (s.type == PT_LOAD && va >= s.vaddr && va + size <= s.vaddr + s.filesz) {
                return (s.offset + va - s.vaddr).toInt()
            }
        }
        throw IllegalArgumentException("VA 0x${va.toString(16)} (+$size) is not file-backed")
    }

    private fun symbols(blob: ByteArray, segments: List<Segment> = segments(blob)): List<Symbol> {
        val dynamic = segments.firstOrNull { it.type == PT_DYNAMIC }
            ?: throw IllegalArgumentException("no PT_DYNAMIC segment")
        val tags = HashMap<Long, Long>()
        var at = dynamic.offset.toInt()
        while (at + 8 <= blob.size) {
            val tag = blob.u32le(at)
            val value = blob.u32le(at + 4)
            if (tag == DT_NULL) break
            tags[tag] = value
            at += 8
        }
        val symtabVa = tags[DT_SYMTAB] ?: throw IllegalArgumentException("no DT_SYMTAB")
        val strtabVa = tags[DT_STRTAB] ?: throw IllegalArgumentException("no DT_STRTAB")
        val strsz = (tags[DT_STRSZ] ?: 0).toInt()
        val syment = (tags[DT_SYMENT] ?: SYM_SIZE.toLong()).toInt()
        require(syment == SYM_SIZE) { "unexpected symbol entry size $syment" }

        val symtabAt = vaToOffset(segments, symtabVa, SYM_SIZE.toLong())
        val strtabAt = vaToOffset(segments, strtabVa, strsz.toLong())
        // The symbol table ends where the string table begins in these cards; bound it by the segment too.
        val symtabEnd = minOf(strtabAt, blob.size)
        val out = ArrayList<Symbol>()
        var pos = symtabAt
        while (pos + SYM_SIZE <= symtabEnd) {
            val nameAt = blob.u32le(pos).toInt()
            val value = blob.u32le(pos + 4)
            val size = blob.u32le(pos + 8)
            if (nameAt in 0 until strsz) {
                val start = strtabAt + nameAt
                var end = start
                while (end < strtabAt + strsz && blob[end] != 0.toByte()) end++
                out += Symbol(String(blob, start, end - start, Charsets.UTF_8), value, size)
            }
            pos += SYM_SIZE
        }
        return out
    }
}

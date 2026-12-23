package app.rfcard.viewer.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

class ParserTest {

    // ── fixture builders ─────────────────────────────────────────────────────

    private fun put16(b: ByteArray, at: Int, v: Int) {
        b[at] = v.toByte(); b[at + 1] = (v shr 8).toByte()
    }

    private fun put32(b: ByteArray, at: Int, v: Long) {
        for (i in 0..3) b[at + i] = (v shr (8 * i)).toByte()
    }

    /** One 50-byte LTE record from (band, dlClass, dlAnt, ulClass, ulAnt) components. */
    private fun lteRecord(vararg components: IntArray): ByteArray {
        val record = ByteArray(50)
        components.forEachIndexed { i, c ->
            val at = 2 + i * 8
            put16(record, at, c[0])
            record[at + 2] = c[1].toByte()
            record[at + 3] = c[2].toByte()
            record[at + 4] = c[3].toByte()
            record[at + 5] = c[4].toByte()
        }
        return record
    }

    /**
     * Legacy ELF card with LTE [records]; optionally EN-DC records (lists of band-group
     * indexes into [groups], each group built by [bandGroup]) for the 5G tables.
     */
    private fun legacyCard(
        records: List<ByteArray>,
        groups: List<ByteArray> = emptyList(),
        endc: List<List<Int>> = emptyList(),
    ): ByteArray {
        val names = mutableListOf(
            "sm8650_lte_combos_info_table_sub_cap_high",
            "sm8650_lte_info_per_band_sub_cap_high",
        )
        if (endc.isNotEmpty()) {
            names += "sm8650_ag_lte_nr5g_combos_info_table_sub_cap_high"
            names += "sm8650_ag_lte_nr5g_info_per_band_sub_cap_high"
            names += "sm8650_NR_band_group_table"
        }
        var strtab = byteArrayOf(0)
        val nameAts = names.map { name ->
            val at = strtab.size
            strtab += name.toByteArray() + byteArrayOf(0)
            at
        }

        val base = 0x1000L
        val headerSize = 52 + 2 * 32
        val dynamicAt = headerSize
        val symtabAt = dynamicAt + 5 * 8
        val strtabAt = symtabAt + (names.size + 1) * 16
        val descriptorAt = strtabAt + strtab.size
        val arrayAt = descriptorAt + 8
        val endcDescriptorAt = arrayAt + records.size * 50
        val endcArrayAt = endcDescriptorAt + 8
        val groupsAt = endcArrayAt + endc.size * 40
        val total = groupsAt + groups.size * 12
        val blob = ByteArray(total)

        // ELF header
        blob[0] = 0x7F; blob[1] = 'E'.code.toByte(); blob[2] = 'L'.code.toByte(); blob[3] = 'F'.code.toByte()
        blob[4] = 1; blob[5] = 1
        put32(blob, 28, 52)          // e_phoff
        put16(blob, 42, 32)          // e_phentsize
        put16(blob, 44, 2)           // e_phnum
        // PT_LOAD covering the whole file
        put32(blob, 52, 1); put32(blob, 56, 0); put32(blob, 60, base); put32(blob, 68, total.toLong())
        // PT_DYNAMIC
        put32(blob, 84, 2); put32(blob, 88, dynamicAt.toLong()); put32(blob, 92, base + dynamicAt)
        put32(blob, 100, 40)
        // Dynamic entries: SYMTAB, STRTAB, STRSZ, SYMENT, NULL
        val tags = listOf(
            6L to base + symtabAt, 5L to base + strtabAt, 10L to strtab.size.toLong(), 11L to 16L, 0L to 0L,
        )
        tags.forEachIndexed { i, (tag, value) ->
            put32(blob, dynamicAt + i * 8, tag); put32(blob, dynamicAt + i * 8 + 4, value)
        }
        // Symbols: null, then one per name
        fun symbol(index: Int, nameAt: Int, value: Long, size: Long) {
            val at = symtabAt + index * 16
            put32(blob, at, nameAt.toLong()); put32(blob, at + 4, value); put32(blob, at + 8, size)
        }
        symbol(1, nameAts[0], base + descriptorAt, 8)
        symbol(2, nameAts[1], base + arrayAt, records.size * 50L)
        if (endc.isNotEmpty()) {
            symbol(3, nameAts[2], base + endcDescriptorAt, 8)
            symbol(4, nameAts[3], base + endcArrayAt, endc.size * 40L)
            symbol(5, nameAts[4], base + groupsAt, groups.size * 12L)
        }
        strtab.copyInto(blob, strtabAt)
        // Descriptor: count + array VA
        put16(blob, descriptorAt, records.size)
        put32(blob, descriptorAt + 4, base + arrayAt)
        records.forEachIndexed { i, r -> r.copyInto(blob, arrayAt + i * 50) }
        if (endc.isNotEmpty()) {
            put16(blob, endcDescriptorAt, endc.size)
            endc.forEachIndexed { i, indexes ->
                val at = endcArrayAt + i * 40
                indexes.forEachIndexed { slot, index -> put16(blob, at + slot * 2, index) }
                put16(blob, at + indexes.size * 2, 0xFFFF)
            }
            groups.forEachIndexed { i, g -> g.copyInto(blob, groupsAt + i * 12) }
        }
        return blob
    }

    private fun varint(v: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var x = v
        while (true) {
            val b = (x and 0x7F).toInt()
            x = x ushr 7
            if (x == 0L) { out.write(b); break }
            out.write(b or 0x80)
        }
        return out.toByteArray()
    }

    private fun protoBytes(number: Int, payload: ByteArray): ByteArray =
        varint((number.toLong() shl 3) or 2) + varint(payload.size.toLong()) + payload

    private fun protoVarint(number: Int, value: Long): ByteArray =
        varint(number.toLong() shl 3) + varint(value)

    /** A 12-byte band group: tech (1=LTE, 2=NR), band, DL/UL class and antenna enums. */
    private fun bandGroup(tech: Int, band: Int, dlClass: Int, dlAnt: Int, ulClass: Int, ulAnt: Int): ByteArray {
        val bg = ByteArray(12)
        val word0 = tech.toLong() or (band.toLong() shl 2) or (dlClass.toLong() shl 11) or (ulClass.toLong() shl 23)
        val word1 = (dlAnt.toLong() shl 7) or (ulAnt.toLong() shl 14)
        put32(bg, 0, word0); put32(bg, 4, word1)
        return bg
    }

    private fun modernCard(): ByteArray {
        // res: LTE 41C-3A plus EN-DC 3A+n78A
        val lte = lteRecord(intArrayOf(41, 3, 8, 1, 1), intArrayOf(3, 1, 2, 0, 0))
        val groups = bandGroup(1, 3, 1, 2, 1, 1) + bandGroup(2, 78, 1, 3, 1, 1)
        val refs = ByteArray(4).also { put16(it, 0, 0); put16(it, 2, 0) }
        val index = ByteArray(4).also { put16(it, 0, 0); put16(it, 2, 1) }
        val offsets = varint(0) + varint(0) // segment offsets for 1- and 2-band records
        val props = ByteArray(12).also { it[2] = 2 } // numBands = 2 at bits 16..21
        val rrc = protoBytes(1, groups) + protoBytes(3, lte) + protoBytes(5, refs) +
            protoVarint(9, 1) + protoBytes(14, index) + protoBytes(15, offsets) + protoBytes(16, props)
        val res = protoBytes(7, rrc)

        // DAT in MBN layout
        val deflater = Deflater(6)
        deflater.setInput(res); deflater.finish()
        val compressed = ByteArray(res.size + 64)
        val compressedSize = deflater.deflate(compressed)
        deflater.end()
        val dat = ByteArray(6 + compressedSize)
        dat[0] = 0x07; dat[1] = 0x2A
        put32(dat, 2, res.size.toLong())
        compressed.copyInto(dat, 6, 0, compressedSize)

        // Large-EFS item for /rfc/0542_0_res.dat
        val path = "/rfc/0542_0_res.dat".toByteArray()
        val itemLength = 12 + path.size + 6 + dat.size
        val item = ByteArray(itemLength)
        put32(item, 0, itemLength.toLong())
        item[4] = 27
        put16(item, 8, 1)
        put16(item, 10, path.size)
        path.copyInto(item, 12)
        put16(item, 12 + path.size, 2)
        put32(item, 12 + path.size + 2, dat.size.toLong())
        dat.copyInto(item, 12 + path.size + 6)

        // MCFG segment: header (count=2, versionSize=0) + item
        val segment = ByteArray(20 + item.size)
        "MCFG".toByteArray().copyInto(segment, 0)
        put32(segment, 8, 2)
        put16(segment, 18, 0)
        item.copyInto(segment, 20)

        // ELF32 wrapper with one PT_LOAD holding the segment
        val blob = ByteArray(52 + 32 + segment.size)
        blob[0] = 0x7F; blob[1] = 'E'.code.toByte(); blob[2] = 'L'.code.toByte(); blob[3] = 'F'.code.toByte()
        blob[4] = 1
        put32(blob, 28, 52); put16(blob, 42, 32); put16(blob, 44, 1)
        put32(blob, 52, 1); put32(blob, 56, 84); put32(blob, 68, segment.size.toLong())
        segment.copyInto(blob, 84)
        return blob
    }

    // ── tests ────────────────────────────────────────────────────────────────

    @Test
    fun legacyParsesLteCombos() {
        val blob = legacyCard(listOf(
            lteRecord(intArrayOf(41, 3, 8, 1, 1), intArrayOf(3, 1, 2, 0, 0)),
            lteRecord(intArrayOf(7, 1, 2, 1, 1), intArrayOf(3, 1, 2, 0, 0), intArrayOf(1, 1, 2, 0, 0)),
        ))
        assertTrue(LegacyCard.looksLike(blob))
        val card = LegacyCard.parse("762_0_0", blob, "fixture")
        assertEquals(CardKind.LEGACY, card.kind)
        assertEquals(listOf("41C-3A", "7A-3A-1A"), card.names(ComboKind.LTE))
        assertEquals(2, card.count(ComboKind.LTE))
    }

    @Test
    fun legacyEndcShowsDlClass() {
        // EN-DC 41A-3C+n78A: DL class comes from band-group bits 11-15.
        val blob = legacyCard(
            records = listOf(lteRecord(intArrayOf(41, 3, 8, 1, 1))),
            groups = listOf(
                bandGroup(1, 41, 1, 2, 0, 0),
                bandGroup(1, 3, 3, 2, 0, 0),
                bandGroup(2, 78, 1, 3, 0, 0),
            ),
            endc = listOf(listOf(0, 1, 2)),
        )
        val card = LegacyCard.parse("762_0_0", blob, "fixture")
        assertEquals(listOf("41A-3C+n78A"), card.names(ComboKind.ENDC))
        assertEquals(1, card.count(ComboKind.ENDC))
    }

    @Test
    fun modernParsesLteAndEndc() {
        val blob = modernCard()
        assertTrue(ModernCard.looksLike(blob))
        val card = ModernCard.parse("0542", blob, "fixture")
        assertEquals(listOf("41C-3A"), card.names(ComboKind.LTE))
        assertEquals(listOf("3A+n78A"), card.names(ComboKind.ENDC))
        assertEquals(0, card.count(ComboKind.NRCA))
    }

    @Test
    fun scanNamesActiveCard() {
        val blob = ByteArray(28 + 44)
        put32(blob, 8, 11)   // words per record
        put32(blob, 12, 762) // active card
        put32(blob, 16, 1)   // record count
        assertEquals(762L, Scan.activeCardNumber(blob))
        assertEquals("762_0_0", Scan.legacyId(762))
        assertEquals("0542", Scan.modernId(542))
    }

    @Test
    fun phonePathsClassifyNames() {
        assertEquals("0542", PhonePaths.modernIdOf("/vendor/firmware_mnt/image/modem_pr/mcfg/configs/mcfg_ddr/rf/rf_config_0542_0_0.mbn"))
        assertEquals("0173", PhonePaths.modernVersionOf("rf_config_0650_0_0_0173.mbn"))
        assertEquals("762_0_0", PhonePaths.legacyIdOf("/vendor/firmware_mnt/image/modem_pr/so/762_0_0.mbn"))
        assertEquals(null, PhonePaths.legacyIdOf("/vendor/firmware_mnt/image/modem_pr/rf/762_0_0.mbn"))
    }
}

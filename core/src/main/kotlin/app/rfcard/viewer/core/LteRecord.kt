package app.rfcard.viewer.core

/**
 * The 50-byte LTE CA record both card families share: a 2-byte header, then six 8-byte component
 * slots (band u16, DL class, DL antenna enum, UL class, UL antenna enum, UL QAM index, pad).
 * Empty slots have band 0. The combo name keeps the stored component order: "41C-28A-3A".
 */
internal object LteRecord {
    const val SIZE = 50
    private const val SLOTS = 6
    private const val SLOT_SIZE = 8

    fun parse(record: ByteArray): Combo {
        require(record.size == SIZE) { "LTE record is ${record.size} bytes, expected $SIZE" }
        val components = ArrayList<Component>()
        for (slot in 0 until SLOTS) {
            val at = 2 + slot * SLOT_SIZE
            val band = record.u16le(at)
            if (band == 0) continue
            components += Component(
                band = band,
                nr = false,
                dlClass = record[at + 2].toInt() and 0xFF,
                dlAnt = record[at + 3].toInt() and 0xFF,
                ulClass = record[at + 4].toInt() and 0xFF,
                ulAnt = record[at + 5].toInt() and 0xFF,
            )
        }
        require(components.isNotEmpty()) { "LTE record has no components" }
        return Combo(ComboKind.LTE, components.joinToString("-") { it.label }, components)
    }

    /** Splits a packed run of records (modern res field 7.3) into combos. */
    fun parseAll(packed: ByteArray): List<Combo> {
        require(packed.size % SIZE == 0) { "packed LTE records: ${packed.size} is not a multiple of $SIZE" }
        return (0 until packed.size step SIZE).map { parse(packed.copyOfRange(it, it + SIZE)) }
    }
}

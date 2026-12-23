package app.rfcard.viewer.core

/** Which family a card file belongs to. */
enum class CardKind { MODERN, LEGACY }

/** The three combo kinds a card can declare. */
enum class ComboKind { LTE, ENDC, NRCA }

/**
 * One component of a combo, as declared in the card.
 *
 * [band] is the band number (41 for B41, 78 for n78); [nr] tells NR from LTE.
 * [dlClass] / [ulClass] are the bandwidth-class letters' indexes (1 = A, 2 = B, ...; 0 = none).
 * [dlAnt] / [ulAnt] are the raw antenna/MIMO enum values from the record, kept for variant display.
 */
data class Component(
    val band: Int,
    val nr: Boolean,
    val dlClass: Int,
    val dlAnt: Int,
    val ulClass: Int,
    val ulAnt: Int,
) {
    val hasUl: Boolean get() = ulClass != 0

    /** "41C", "n78A", "3A" — band plus DL class letter. */
    val label: String
        get() = (if (nr) "n" else "") + band + if (dlClass in 1..26) ('@' + dlClass).toString() else ""

    /** Detail line for variant display, e.g. "B41C DL ant=3 UL A ant=1". */
    val detail: String
        get() = buildString {
            append(if (nr) "n" else "B").append(band)
            if (dlClass in 1..26) append('@' + dlClass)
            append(" DL ant=").append(dlAnt)
            if (hasUl) {
                append(" UL ")
                if (ulClass in 1..26) append('@' + ulClass)
                append(" ant=").append(ulAnt)
            }
        }
}

/** One declared combo record. Records sharing [name] are variants of the same combo. */
data class Combo(
    val kind: ComboKind,
    val name: String,
    val components: List<Component>,
) {
    val detail: String get() = components.joinToString(" + ") { it.detail }
}

/** A parsed RF card: its id ("0542" modern, "762_0_0" legacy) and every combo it declares. */
data class RfCard(
    val id: String,
    val kind: CardKind,
    val combos: List<Combo>,
    /** Where the bytes came from (a firmware path, or "EFS override"). */
    val source: String,
) {
    fun count(kind: ComboKind): Int = combos.count { it.kind == kind }

    /** Distinct combo names of one kind, in first-seen order. */
    fun names(kind: ComboKind): List<String> =
        combos.filter { it.kind == kind }.map { it.name }.distinct()

    fun variants(name: String): List<Combo> = combos.filter { it.name == name }
}

/** Little-endian readers shared by the parsers. */
internal fun ByteArray.u16le(at: Int): Int {
    require(at in 0..size - 2) { "u16 read out of bounds at $at" }
    return (this[at].toInt() and 0xFF) or ((this[at + 1].toInt() and 0xFF) shl 8)
}

internal fun ByteArray.u32le(at: Int): Long {
    require(at in 0..size - 4) { "u32 read out of bounds at $at" }
    return (this[at].toLong() and 0xFF) or
        ((this[at + 1].toLong() and 0xFF) shl 8) or
        ((this[at + 2].toLong() and 0xFF) shl 16) or
        ((this[at + 3].toLong() and 0xFF) shl 24)
}

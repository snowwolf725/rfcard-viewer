package app.rfcard.viewer.core

/**
 * `/rfc/rffe_scan/rffe_scan.dat`: written by the modem when it scans its RF buses at boot.
 * u32 words; header word 2 (offset 8) is words per record, word 3 the active RF card number,
 * word 4 the record count; records start at offset 28. Only the card number is needed here.
 */
object Scan {
    const val PATH = "/rfc/rffe_scan/rffe_scan.dat"

    /** The active card number (762, 542, ...), or null when the blob is not a scan file. */
    fun activeCardNumber(blob: ByteArray): Long? {
        if (blob.size < 28) return null
        val wordsPerRecord = blob.u32le(8)
        val card = blob.u32le(12)
        val count = blob.u32le(16)
        if (wordsPerRecord < 11 || count !in 0..4096 || card == 0L) return null
        return card
    }

    /** Modern card id as the MBN names it: 542 → "0542". */
    fun modernId(card: Long): String = "%04d".format(card)

    /** Legacy card id as the file names it: 762 → "762_0_0". */
    fun legacyId(card: Long): String = "${card}_0_0"
}

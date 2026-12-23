package app.rfcard.viewer.core

/**
 * A minimal schema-less protobuf reader: fields are identified by number and wire type only,
 * which is all the reverse-engineered RF card format needs. Unknown fields are simply skipped
 * by callers that do not ask for them.
 */
internal class ProtoField(val number: Int, val wire: Int, val varint: Long, val bytes: ByteArray?) {
    val valueBytes: ByteArray get() = bytes ?: ByteArray(0)
}

internal fun protobufFields(data: ByteArray): List<ProtoField> {
    val out = ArrayList<ProtoField>()
    var pos = 0
    fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            require(pos < data.size) { "truncated protobuf varint" }
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) return result
            shift += 7
            require(shift < 64) { "protobuf varint too long" }
        }
    }
    while (pos < data.size) {
        val tag = varint()
        val number = (tag ushr 3).toInt()
        val wire = (tag and 7).toInt()
        when (wire) {
            0 -> out += ProtoField(number, wire, varint(), null)
            1 -> {
                require(pos + 8 <= data.size) { "truncated 64-bit field" }
                out += ProtoField(number, wire, 0, data.copyOfRange(pos, pos + 8)); pos += 8
            }
            2 -> {
                val length = varint().toInt()
                require(length >= 0 && pos + length <= data.size) { "truncated length-delimited field" }
                out += ProtoField(number, wire, 0, data.copyOfRange(pos, pos + length)); pos += length
            }
            5 -> {
                require(pos + 4 <= data.size) { "truncated 32-bit field" }
                out += ProtoField(number, wire, 0, data.copyOfRange(pos, pos + 4)); pos += 4
            }
            else -> throw IllegalArgumentException("unsupported protobuf wire type $wire")
        }
    }
    return out
}

internal fun List<ProtoField>.field(number: Int): ProtoField? = firstOrNull { it.number == number }

internal fun packedVarints(data: ByteArray): List<Int> {
    val out = ArrayList<Int>()
    var pos = 0
    while (pos < data.size) {
        var result = 0L
        var shift = 0
        while (true) {
            require(pos < data.size) { "truncated packed varint" }
            val b = data[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
        }
        out += result.toInt()
    }
    return out
}

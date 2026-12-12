package dev.pane.receiver

/**
 * Minimal Apple binary plist ("bplist00") reader.
 * Returns: Map<String, Any?>, List<Any?>, Long, Double, Boolean, String, ByteArray or null.
 */
object PlistReader {

    fun parse(data: ByteArray): Any? {
        if (data.size < 40) return null
        if (String(data, 0, 8, Charsets.ISO_8859_1) != "bplist00") return null
        val t = data.size - 32
        val offSize = data[t + 6].toInt() and 0xFF
        val refSize = data[t + 7].toInt() and 0xFF
        val numObjects = readBE(data, t + 8, 8).toInt()
        val top = readBE(data, t + 16, 8).toInt()
        val tableOff = readBE(data, t + 24, 8).toInt()
        if (offSize !in 1..8 || refSize !in 1..8 || numObjects <= 0) return null

        fun offsetOf(i: Int): Int = readBE(data, tableOff + i * offSize, offSize).toInt()

        fun lengthAt(pos: Int, lo: Int): Pair<Int, Int> {
            // returns (length, header bytes consumed)
            if (lo != 0xF) return Pair(lo, 1)
            val m = data[pos + 1].toInt() and 0xFF
            val n = 1 shl (m and 0x0F)
            return Pair(readBE(data, pos + 2, n).toInt(), 2 + n)
        }

        fun parseObj(index: Int, depth: Int): Any? {
            if (depth > 32 || index < 0 || index >= numObjects) return null
            val pos = offsetOf(index)
            val marker = data[pos].toInt() and 0xFF
            val hi = marker shr 4
            val lo = marker and 0x0F
            return when (hi) {
                0x0 -> when (lo) {
                    0x8 -> false
                    0x9 -> true
                    else -> null
                }
                0x1 -> readBE(data, pos + 1, 1 shl lo)
                0x2 -> if (lo == 2) {
                    java.lang.Float.intBitsToFloat(readBE(data, pos + 1, 4).toInt()).toDouble()
                } else {
                    java.lang.Double.longBitsToDouble(readBE(data, pos + 1, 8))
                }
                0x3 -> java.lang.Double.longBitsToDouble(readBE(data, pos + 1, 8))
                0x4 -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    data.copyOfRange(pos + hdr, pos + hdr + len)
                }
                0x5 -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    String(data, pos + hdr, len, Charsets.US_ASCII)
                }
                0x6 -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    String(data, pos + hdr, len * 2, Charsets.UTF_16BE)
                }
                0x7 -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    String(data, pos + hdr, len, Charsets.UTF_8)
                }
                0x8 -> readBE(data, pos + 1, lo + 1)
                0xA, 0xC -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    val list = ArrayList<Any?>(len)
                    for (i in 0 until len) {
                        val ref = readBE(data, pos + hdr + i * refSize, refSize).toInt()
                        list.add(parseObj(ref, depth + 1))
                    }
                    list
                }
                0xD -> {
                    val (len, hdr) = lengthAt(pos, lo)
                    val map = LinkedHashMap<String, Any?>()
                    for (i in 0 until len) {
                        val kRef = readBE(data, pos + hdr + i * refSize, refSize).toInt()
                        val vRef = readBE(data, pos + hdr + (len + i) * refSize, refSize).toInt()
                        val key = parseObj(kRef, depth + 1) as? String ?: continue
                        map[key] = parseObj(vRef, depth + 1)
                    }
                    map
                }
                else -> null
            }
        }

        return try {
            parseObj(top, 0)
        } catch (e: Exception) {
            null
        }
    }

    private fun readBE(data: ByteArray, pos: Int, n: Int): Long {
        var v = 0L
        for (i in 0 until n) v = (v shl 8) or (data[pos + i].toLong() and 0xFF)
        return v
    }

    /** Human-readable summary for the log. Binary data is shown as a size only (keys stay out of logs). */
    fun describe(v: Any?, indent: String = ""): String = when (v) {
        null -> "null"
        is ByteArray -> "<data ${v.size} bytes>"
        is String -> "\"$v\""
        is Map<*, *> -> v.entries.joinToString("\n") { (k, x) ->
            if (x is Map<*, *> || x is List<*>) "$indent$k:\n${describe(x, "$indent  ")}"
            else "$indent$k: ${describe(x)}"
        }
        is List<*> -> v.withIndex().joinToString("\n") { (i, x) ->
            if (x is Map<*, *> || x is List<*>) "$indent[$i]\n${describe(x, "$indent  ")}"
            else "$indent[$i] ${describe(x)}"
        }
        else -> v.toString()
    }
}

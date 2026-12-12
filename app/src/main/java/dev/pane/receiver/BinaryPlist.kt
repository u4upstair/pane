package dev.pane.receiver

import java.io.ByteArrayOutputStream

/**
 * Minimal Apple binary plist ("bplist00") writer.
 * Supports: Boolean, Int/Long, Double, ASCII String, ByteArray, List, Map<String, *>.
 * Object refs are 2 bytes and offsets are 4 bytes, which is plenty for small replies.
 */
object BinaryPlist {

    fun encode(root: Any): ByteArray {
        val objects = ArrayList<ByteArray>()

        fun lenHeader(marker: Int, n: Int): ByteArray {
            val o = ByteArrayOutputStream()
            if (n < 15) {
                o.write(marker or n)
            } else {
                o.write(marker or 0x0F)
                if (n < 256) {
                    o.write(0x10)
                    o.write(n)
                } else {
                    o.write(0x11)
                    o.write(n shr 8)
                    o.write(n and 0xFF)
                }
            }
            return o.toByteArray()
        }

        fun writeLong(o: ByteArrayOutputStream, v: Long, bytes: Int) {
            for (i in bytes - 1 downTo 0) o.write(((v shr (8 * i)) and 0xFF).toInt())
        }

        fun add(v: Any): Int {
            val o = ByteArrayOutputStream()
            when (v) {
                is Boolean -> o.write(if (v) 0x09 else 0x08)
                is Int -> {
                    o.write(0x13)
                    writeLong(o, v.toLong(), 8)
                }
                is Long -> {
                    o.write(0x13)
                    writeLong(o, v, 8)
                }
                is Double -> {
                    o.write(0x23)
                    writeLong(o, java.lang.Double.doubleToLongBits(v), 8)
                }
                is String -> {
                    val b = v.toByteArray(Charsets.US_ASCII)
                    o.write(lenHeader(0x50, b.size))
                    o.write(b)
                }
                is ByteArray -> {
                    o.write(lenHeader(0x40, v.size))
                    o.write(v)
                }
                is List<*> -> {
                    val refs = v.map { add(it!!) }
                    o.write(lenHeader(0xA0, refs.size))
                    refs.forEach { writeLong(o, it.toLong(), 2) }
                }
                is Map<*, *> -> {
                    val keyRefs = v.keys.map { add(it as String) }
                    val valRefs = v.values.map { add(it!!) }
                    o.write(lenHeader(0xD0, keyRefs.size))
                    keyRefs.forEach { writeLong(o, it.toLong(), 2) }
                    valRefs.forEach { writeLong(o, it.toLong(), 2) }
                }
                else -> throw IllegalArgumentException("Unsupported plist type: ${v::class}")
            }
            objects.add(o.toByteArray())
            return objects.size - 1
        }

        val top = add(root)

        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray(Charsets.US_ASCII))

        val offsets = LongArray(objects.size)
        var pos = 8L
        for ((i, obj) in objects.withIndex()) {
            offsets[i] = pos
            out.write(obj)
            pos += obj.size
        }

        val offsetTableStart = pos
        for (off in offsets) writeLong(out, off, 4)

        // 32-byte trailer
        repeat(6) { out.write(0) }          // 5 unused + 1 sort version
        out.write(4)                         // offset int size
        out.write(2)                         // object ref size
        writeLong(out, objects.size.toLong(), 8)
        writeLong(out, top.toLong(), 8)
        writeLong(out, offsetTableStart, 8)

        return out.toByteArray()
    }
}

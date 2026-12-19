package org.ims.runlogger.core

import java.io.File

/** Independent, strict FIT reader used only by tests (checks header, both CRCs, definitions and sizes). */
class FitMsg(val global: Int, val fields: Map<Int, Any?>)

object FitDecoder {
    class Def(val global: Int, val fields: List<Triple<Int, Int, Int>>)  // num,size,type

    fun decode(f: File): List<FitMsg> {
        val b = f.readBytes()
        require(b[0].toInt() == 14) { "header size" }
        require(String(b, 8, 4) == ".FIT") { "signature" }
        val dataSize = (u(b, 4) or (u(b, 5) shl 8) or (u(b, 6) shl 16) or (u(b, 7) shl 24)).toLong() and 0xFFFFFFFFL
        require(b.size.toLong() == 14 + dataSize + 2) { "size mismatch: ${b.size} vs ${14 + dataSize + 2}" }
        require(FitCrc.of(b, 0, 12) == (u(b, 12) or (u(b, 13) shl 8))) { "header crc" }
        require(FitCrc.of(b, 0, b.size - 2) == (u(b, b.size - 2) or (u(b, b.size - 1) shl 8))) { "file crc" }
        val defs = HashMap<Int, Def>(); val out = ArrayList<FitMsg>()
        var i = 14; val end = 14 + dataSize.toInt()
        while (i < end) {
            val h = u(b, i++)
            require(h and 0x80 == 0) { "compressed headers not expected" }
            val local = h and 0x0F
            if (h and 0x40 != 0) {
                i++ // reserved
                require(u(b, i++) == 0) { "only little endian" }
                val g = u(b, i) or (u(b, i + 1) shl 8); i += 2
                val n = u(b, i++)
                val fl = ArrayList<Triple<Int, Int, Int>>()
                repeat(n) { fl.add(Triple(u(b, i), u(b, i + 1), u(b, i + 2))); i += 3 }
                if (h and 0x20 != 0) {        // developer fields: shown under key 1000 + field number, as unsigned numbers
                    val nd = u(b, i++)
                    repeat(nd) { fl.add(Triple(1000 + u(b, i), u(b, i + 1), if (u(b, i + 1) == 2) 0x84 else 0x02)); i += 3 }
                }
                defs[local] = Def(g, fl)
            } else {
                val d = defs[local] ?: error("data before definition")
                val m = LinkedHashMap<Int, Any?>()
                for ((num, size, type) in d.fields) {
                    val base = type and 0x1F
                    m[num] = when (base) {
                        7 -> String(b, i, size, Charsets.UTF_8).trimEnd('\u0000')
                        else -> {
                            val es = when (base) { 0, 1, 2, 10 -> 1; 3, 4, 11 -> 2; else -> 4 }
                            val vals = (0 until size / es).map { k -> var v = 0L; for (x in 0 until es) v = v or (u(b, i + k * es + x).toLong() shl (8 * x)); v }
                            val signed = type == 0x83 || type == 0x85
                            val conv = vals.map { v -> if (signed && es == 2) v.toShort().toLong() else if (signed && es == 4) v.toInt().toLong() else v }
                            if (conv.size == 1) conv[0] else conv
                        }
                    }
                    i += size
                }
                out.add(FitMsg(d.global, m))
            }
        }
        require(i == end) { "ran past data section" }
        return out
    }
    private fun u(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
}

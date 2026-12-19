package org.ims.runlogger.core

import java.io.File
import java.io.RandomAccessFile

/**
 * Minimal streaming FIT encoder (protocol 2.0). Writes straight to disk so memory stays flat on long runs.
 * Little-endian, definition message then data messages, header (14 bytes) and trailing CRC.
 */
object FitBase {
    const val ENUM = 0x00; const val UINT8 = 0x02; const val SINT16 = 0x83; const val UINT16 = 0x84
    const val SINT32 = 0x85; const val UINT32 = 0x86; const val STRING = 0x07; const val UINT32Z = 0x8C

    fun size(t: Int) = when (t) { ENUM, UINT8, STRING -> 1; SINT16, UINT16 -> 2; SINT32, UINT32, UINT32Z -> 4; else -> error("type $t") }
    fun invalid(t: Int): Long = when (t) {
        ENUM, UINT8 -> 0xFF; UINT16 -> 0xFFFF; SINT16 -> 0x7FFF; SINT32 -> 0x7FFFFFFF; UINT32 -> 0xFFFFFFFFL; UINT32Z -> 0
        else -> 0
    }
}

/** A field in a definition message. [bytes] is the total size (array = several elements; string = byte length). */
class Fd(val num: Int, val type: Int, val bytes: Int = FitBase.size(type))

/** A developer (custom) field: described once by a field_description message with the same developer index and number. */
class Dfd(val num: Int, val type: Int, val devIndex: Int)

object FitCrc {
    private val T = intArrayOf(0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401, 0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400)
    fun update(crc: Int, b: Int): Int {
        var c = crc
        var tmp = T[c and 0xF]; c = (c shr 4) and 0x0FFF; c = c xor tmp xor T[b and 0xF]
        tmp = T[c and 0xF]; c = (c shr 4) and 0x0FFF; c = c xor tmp xor T[(b shr 4) and 0xF]
        return c
    }
    fun of(buf: ByteArray, off: Int = 0, len: Int = buf.size): Int { var c = 0; for (i in off until off + len) c = update(c, buf[i].toInt() and 0xFF); return c }
}

class FitWriter(private val file: File, private val profileVersion: Int = 2140) : AutoCloseable {
    private val raf = RandomAccessFile(file, "rw")
    private val buf = java.io.ByteArrayOutputStream(64 * 1024)
    private val defs = HashMap<Int, List<Fd>>()
    private var dataBytes = 0L
    private var closed = false

    init { raf.setLength(0); raf.write(ByteArray(14)) }   // header placeholder

    private fun put(b: ByteArray) { buf.write(b); dataBytes += b.size; if (buf.size() >= 60 * 1024) drain() }
    private fun drain() { raf.write(buf.toByteArray()); buf.reset() }

    /** Developer fields come after the normal ones in both the definition and in every data message. */
    fun define(local: Int, globalMsg: Int, fields: List<Fd>, dev: List<Dfd> = emptyList()) {
        require(local in 0..15)
        defs[local] = fields + dev.map { Fd(it.num, it.type) }
        val o = java.io.ByteArrayOutputStream()
        o.write(0x40 or (if (dev.isNotEmpty()) 0x20 else 0) or local)     // header, then reserved, little-endian
        o.write(0); o.write(0)
        o.write(globalMsg and 0xFF); o.write((globalMsg shr 8) and 0xFF)
        o.write(fields.size)
        for (f in fields) { o.write(f.num); o.write(f.bytes); o.write(f.type) }
        if (dev.isNotEmpty()) { o.write(dev.size); for (d in dev) { o.write(d.num); o.write(FitBase.size(d.type)); o.write(d.devIndex) } }
        put(o.toByteArray())
    }

    /** Values per field: null = invalid, Long = number, String = string, List<Long?> = array. */
    fun data(local: Int, vararg values: Any?) {
        val fields = defs[local] ?: error("no definition for local $local")
        require(values.size == fields.size) { "expected ${fields.size} values, got ${values.size}" }
        val o = java.io.ByteArrayOutputStream()
        o.write(local)
        for ((i, f) in fields.withIndex()) {
            val v = values[i]
            when {
                f.type == FitBase.STRING -> {
                    val b = ((v as? String) ?: "").toByteArray(Charsets.UTF_8)
                    val out = ByteArray(f.bytes)
                    System.arraycopy(b, 0, out, 0, minOf(b.size, f.bytes - 1))   // always null-terminated
                    o.write(out)
                }
                v is List<*> -> {
                    val es = FitBase.size(f.type); val n = f.bytes / es
                    for (k in 0 until n) writeNum(o, f.type, (v.getOrNull(k) as? Number)?.toLong())
                }
                else -> {
                    val es = FitBase.size(f.type); val n = f.bytes / es
                    writeNum(o, f.type, (v as? Number)?.toLong())
                    for (k in 1 until n) writeNum(o, f.type, null)
                }
            }
        }
        put(o.toByteArray())
    }

    private fun writeNum(o: java.io.ByteArrayOutputStream, type: Int, v: Long?) {
        val x = v ?: FitBase.invalid(type)
        val n = FitBase.size(type)
        for (i in 0 until n) o.write(((x shr (8 * i)) and 0xFF).toInt())
    }

    override fun close() {
        if (closed) return
        closed = true
        drain()
        val h = ByteArray(14)
        h[0] = 14; h[1] = 0x20
        h[2] = (profileVersion and 0xFF).toByte(); h[3] = ((profileVersion shr 8) and 0xFF).toByte()
        for (i in 0 until 4) h[4 + i] = ((dataBytes shr (8 * i)) and 0xFF).toByte()
        h[8] = '.'.code.toByte(); h[9] = 'F'.code.toByte(); h[10] = 'I'.code.toByte(); h[11] = 'T'.code.toByte()
        val hc = FitCrc.of(h, 0, 12)
        h[12] = (hc and 0xFF).toByte(); h[13] = ((hc shr 8) and 0xFF).toByte()
        raf.seek(0); raf.write(h)
        // CRC over the whole file (header + data), streamed
        raf.seek(0)
        var crc = 0
        val chunk = ByteArray(64 * 1024)
        var left = 14 + dataBytes
        while (left > 0) {
            val n = raf.read(chunk, 0, minOf(chunk.size.toLong(), left).toInt())
            if (n <= 0) break
            for (i in 0 until n) crc = FitCrc.update(crc, chunk[i].toInt() and 0xFF)
            left -= n
        }
        raf.seek(14 + dataBytes)
        raf.write(crc and 0xFF); raf.write((crc shr 8) and 0xFF)
        raf.fd.sync()
        raf.close()
    }
}

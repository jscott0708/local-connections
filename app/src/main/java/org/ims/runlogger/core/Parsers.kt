package org.ims.runlogger.core

/** Bluetooth standard-profile parsers. All values little-endian. Return null when the packet is too short. */

data class HrReading(val bpm: Int, val rrMs: List<Int>, val contactSupported: Boolean = false, val contactDetected: Boolean = true)

data class RscReading(
    val speedMps: Double,
    val cadenceSpm: Int,            // steps per minute (BANK: the sensor sends strides per minute, one foot; we double it)
    val strideLengthM: Double?,     // null if not present
    val totalDistanceM: Double?,    // null if not present
    val running: Boolean,
)

data class PowerReading(val watts: Int)

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
private fun u16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
private fun s16(b: ByteArray, i: Int) = u16(b, i).toShort().toInt()
private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)

object Parsers {
    /** Heart Rate Measurement 0x2A37. RR values arrive in 1/1024 s; converted to ms (rounded). */
    fun heartRate(b: ByteArray): HrReading? {
        if (b.isEmpty()) return null
        val flags = u8(b, 0)
        var i = 1
        val bpm: Int
        if (flags and 0x01 != 0) {
            if (b.size < i + 2) return null
            bpm = u16(b, i); i += 2
        } else {
            if (b.size < i + 1) return null
            bpm = u8(b, i); i += 1
        }
        if (flags and 0x08 != 0) { // energy expended present
            if (b.size < i + 2) return null
            i += 2
        }
        val rr = ArrayList<Int>()
        if (flags and 0x10 != 0) {
            while (i + 1 < b.size) {
                val raw = u16(b, i); i += 2
                rr.add(Math.round(raw * 1000.0 / 1024.0).toInt())
            }
        }
        val supported = flags and 0x04 != 0
        val detected = flags and 0x02 != 0
        return HrReading(bpm, rr, supported, if (supported) detected else true)
    }

    /** RSC Measurement 0x2A53. */
    fun rsc(b: ByteArray): RscReading? {
        if (b.size < 4) return null
        val flags = u8(b, 0)
        val speed = u16(b, 1) / 256.0
        val cad = u8(b, 3) * 2          // sensor value is per foot (strides/min); steps/min = twice that
        var i = 4
        var stride: Double? = null
        var dist: Double? = null
        if (flags and 0x01 != 0) {
            if (b.size < i + 2) return null
            stride = u16(b, i) / 100.0; i += 2
        }
        if (flags and 0x02 != 0) {
            if (b.size < i + 4) return null
            dist = u32(b, i) / 10.0; i += 4
        }
        return RscReading(speed, cad, stride, dist, flags and 0x04 != 0)
    }

    /** Cycling Power Measurement 0x2A63. Only instantaneous power is decoded in v1. */
    fun power(b: ByteArray): PowerReading? {
        if (b.size < 4) return null
        return PowerReading(s16(b, 2))
    }

    fun hexToBytes(h: String): ByteArray = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** FIT running cadence is strides/min (steps/2); the remainder goes to fractional_cadence (1/128 units). */
    fun fitCadence(stepsPerMin: Int): Pair<Int, Int> {
        val strides = stepsPerMin / 2
        val frac = if (stepsPerMin % 2 == 1) 64 else 0
        return strides to frac
    }
}

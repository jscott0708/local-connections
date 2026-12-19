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

    // ---- Stryd's own stream (service 7e78aa18, characteristic 7e78aa19), ~1 packet of each type per second.
    // Decoded by lining raw packets up against a Garmin file that carries the same data under Stryd's own field names
    // (agreement over a 2h17m run: ground contact, vertical oscillation, form power, leg spring stiffness, impact loading,
    // humidity, temperature, air power and vertical ratio all matched; means within 1-2%).
    // Packet 0x32 ("A"), little-endian: [1] impact loading (bw/s)  [2-3] humidity x4 (%)  [4-5] ground contact (ms)
    //   [6-7] vertical oscillation (mm)  [8-9] form power (W)  [10-11] leg spring stiffness x8 (kN/m)
    //   [12-15] int32, not identified  [16-17] temperature x100 (C)  [18-19] air power (W)
    // Packet 0x36 ("B"): [4-5] vertical ratio x100 (%).  Everything else seen so far in B is zero.
    // While the pod is not moving, ground contact / oscillation / power values are 0 (humidity and temperature still arrive).
    class DynA(val impactLoading: Int, val humidityX4: Int, val gctMs: Int, val voMm: Int, val formPowerW: Int, val lssX8: Int, val tempX100: Int, val airPowerW: Int) {
        val moving: Boolean get() = gctMs > 0
        val humidityPct: Double get() = humidityX4 / 4.0
        val tempC: Double get() = tempX100 / 100.0
        val lssKnPerM: Double get() = lssX8 / 8.0
    }
    fun strydDynA(b: ByteArray): DynA? {
        if (b.size < 20 || (b[0].toInt() and 0xFF) != 0x32) return null
        return DynA(u8(b, 1), u16(b, 2), u16(b, 4), u16(b, 6), u16(b, 8), u16(b, 10), u16(b, 16), u16(b, 18))
    }
    /** Vertical ratio x100 (percent), or null when the pod is still. */
    fun strydVerticalRatioX100(b: ByteArray): Int? {
        if (b.size < 20 || (b[0].toInt() and 0xFF) != 0x36) return null
        return u16(b, 4).takeIf { it > 0 }
    }
}

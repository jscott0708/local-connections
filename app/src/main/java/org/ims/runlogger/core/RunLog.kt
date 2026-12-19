package org.ims.runlogger.core

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader

/** One line of the raw .jsonl safety copy. t = unix ms (phone clock), m = monotonic ms. */
class Ev(val t: Long, val m: Long, val k: String, val f: Map<String, Any?>)

object LogLines {
    private fun base(t: Long, m: Long, k: String, vararg p: Pair<String, Any?>): String =
        Json.obj("t" to t, "m" to m, "k" to k, *p)

    fun hr(t: Long, m: Long, bpm: Int, rr: List<Int>) = base(t, m, "hr", "bpm" to bpm, "rr" to rr)
    fun rsc(t: Long, m: Long, r: RscReading) = base(
        t, m, "rsc", "spd" to r.speedMps, "cad" to r.cadenceSpm, "stride" to r.strideLengthM, "dist" to r.totalDistanceM, "run" to r.running
    )
    fun power(t: Long, m: Long, w: Int) = base(t, m, "power", "w" to w)
    fun raw(t: Long, m: Long, dev: String, chr: String, bytes: ByteArray) = base(t, m, "raw", "dev" to dev, "chr" to chr, "hex" to hex(bytes))
    fun battery(t: Long, m: Long, dev: String, pct: Int) = base(t, m, "battery", "dev" to dev, "pct" to pct)
    fun event(t: Long, m: Long, name: String, vararg p: Pair<String, Any?>) = base(t, m, "event", "e" to name, *p)
    fun gps(t: Long, m: Long, lat: Double, lon: Double, alt: Double?) = base(t, m, "gps", "lat" to lat, "lon" to lon, "alt" to alt)
    fun lap(t: Long, m: Long) = base(t, m, "lap")

    fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append(String.format("%02x", x.toInt() and 0xFF))
        return sb.toString()
    }
}

/** Appends lines and makes them durable. Call [flush] at least every 10 s from the service. */
class JsonlWriter(val file: File) {
    private val fos = FileOutputStream(file, true)
    private val out = java.io.BufferedWriter(java.io.OutputStreamWriter(fos, Charsets.UTF_8), 16 * 1024)
    @Volatile private var closed = false

    @Synchronized fun write(line: String) { if (closed) return; out.write(line); out.write("\n") }

    /** Push buffered lines to the OS and force them to storage. */
    @Synchronized fun flush() { if (closed) return; out.flush(); try { fos.fd.sync() } catch (_: Exception) { } }

    @Synchronized fun close() { if (closed) return; flush(); closed = true; out.close() }
}

object RunLogReader {
    /** Streams events; damaged lines (a cut-off last line after a crash) are skipped and counted. */
    fun forEach(file: File, onSkip: (() -> Unit)? = null, action: (Ev) -> Unit) {
        BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024).use { r ->
            while (true) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                val m = Json.parseObject(line)
                val t = m?.lng("t"); val mm = m?.lng("m"); val k = m?.str("k")
                if (m == null || t == null || mm == null || k == null) { onSkip?.invoke(); continue }
                action(Ev(t, mm, k, m))
            }
        }
    }
}

/**
 * Makes Stryd's total distance continuous. When a sensor reconnects its counter may restart from 0;
 * we then carry on from the last value. If the sensor sends no distance, speed is integrated instead.
 */
class DistanceTracker {
    var meters = 0.0; private set
    private var offset = 0.0
    private var lastRaw: Double? = null
    private var lastT: Long? = null
    private var lastSpeed = 0.0
    private var sawRawDistance = false

    fun onRsc(tMs: Long, speedMps: Double, rawTotalM: Double?) {
        val lt = lastT
        if (rawTotalM != null) {
            sawRawDistance = true
            val lr = lastRaw
            if (lr != null && rawTotalM < lr - 0.05) offset += lr   // counter restarted
            lastRaw = rawTotalM
            meters = offset + rawTotalM
        } else if (!sawRawDistance && lt != null) {
            val dt = (tMs - lt).coerceIn(0, 5000) / 1000.0
            meters += lastSpeed * dt
        }
        lastT = tMs; lastSpeed = speedMps
    }
}

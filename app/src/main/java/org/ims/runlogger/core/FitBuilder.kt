package org.ims.runlogger.core

import java.io.File

/**
 * Turns a .raw.jsonl safety copy into a .fit activity. The same code runs at Stop and when recovering
 * a run after a crash, so both give identical files. Streams the log twice; memory use does not grow with run length.
 *
 * Timeline: FIT time = first event's phone time + (monotonic delta), so phone clock jumps cannot bend the run.
 */
object FitBuilder {
    const val FIT_EPOCH_UNIX_S = 631065600L
    private const val STALE_MS = 5000L
    private const val MSG_FILE_ID = 0; private const val MSG_SESSION = 18; private const val MSG_LAP = 19
    private const val MSG_RECORD = 20; private const val MSG_EVENT = 21; private const val MSG_DEVICE_INFO = 23
    private const val MSG_ACTIVITY = 34; private const val MSG_HRV = 78
    private const val MSG_DEV_ID = 207; private const val MSG_FIELD_DESC = 206

    class Result(val records: Int, val laps: Int, val hrvValues: Int, val distanceM: Double, val timerMs: Long, val startUnixMs: Long, val skippedLines: Int, val hasGps: Boolean, val avgHr: Int? = null)

    class Dev(val role: String, val name: String?, val model: String?, val fw: String?, val serial: String?, val mfr: Int?)

    private class Acc {
        var startMs = 0L; var startDist = 0.0; var secs = 0
        var hrSum = 0L; var hrN = 0; var hrMax = 0
        var cadSum = 0L; var cadN = 0
        var pwSum = 0L; var pwN = 0
        var spdMax = 0.0
        var ascent = 0.0
        fun reset(startMs: Long, dist: Double) { this.startMs = startMs; startDist = dist; secs = 0; hrSum = 0; hrN = 0; hrMax = 0; cadSum = 0; cadN = 0; pwSum = 0; pwN = 0; spdMax = 0.0; ascent = 0.0 }
    }

    fun build(jsonl: File, fitOut: File, tzOffsetSeconds: Int = 0): Result {
        // ---- pass 1: scan
        var hasGps = false; var firstT = -1L; var firstM = 0L; var lastM = 0L; var skipped = 0
        val devices = LinkedHashMap<String, Dev>()
        RunLogReader.forEach(jsonl, { skipped++ }) { e ->
            if (firstT < 0) { firstT = e.t; firstM = e.m }
            if (e.m > lastM) lastM = e.m
            if (e.k == "gps") hasGps = true
            if (e.k == "event" && e.f.str("e") == "device") {
                val role = e.f.str("role") ?: "other"
                devices[role] = Dev(role, e.f.str("name"), e.f.str("model"), e.f.str("fw"), e.f.str("serial"), e.f.int("mfr"))
            }
        }
        require(firstT >= 0) { "empty run log" }
        val startMs = firstT
        fun fitMs(m: Long) = startMs + (m - firstM)
        fun fitTs(ms: Long) = ((ms / 1000) - FIT_EPOCH_UNIX_S).coerceAtLeast(0)

        FitWriter(fitOut).use { w ->
            // ---- definitions
            w.define(0, MSG_FILE_ID, listOf(Fd(0, FitBase.ENUM), Fd(1, FitBase.UINT16), Fd(2, FitBase.UINT16), Fd(4, FitBase.UINT32), Fd(8, FitBase.STRING, 16)))
            w.define(1, MSG_DEVICE_INFO, listOf(Fd(253, FitBase.UINT32), Fd(0, FitBase.UINT8), Fd(2, FitBase.UINT16), Fd(3, FitBase.UINT32Z), Fd(5, FitBase.UINT16), Fd(25, FitBase.ENUM), Fd(27, FitBase.STRING, 24)))
            w.define(2, MSG_EVENT, listOf(Fd(253, FitBase.UINT32), Fd(0, FitBase.ENUM), Fd(1, FitBase.ENUM), Fd(4, FitBase.UINT8)))
            val rec = ArrayList<Fd>().apply {
                add(Fd(253, FitBase.UINT32))
                if (hasGps) { add(Fd(0, FitBase.SINT32)); add(Fd(1, FitBase.SINT32)); add(Fd(78, FitBase.UINT32)) }
                add(Fd(3, FitBase.UINT8)); add(Fd(4, FitBase.UINT8)); add(Fd(5, FitBase.UINT32)); add(Fd(7, FitBase.UINT16)); add(Fd(53, FitBase.UINT8)); add(Fd(73, FitBase.UINT32)); add(Fd(30, FitBase.UINT8))
                // running dynamics (standard FIT fields, same ones Garmin watches write): vertical oscillation, stance %, stance time, vertical ratio, stance balance, step length
                add(Fd(39, FitBase.UINT16)); add(Fd(40, FitBase.UINT16)); add(Fd(41, FitBase.UINT16)); add(Fd(83, FitBase.UINT16)); add(Fd(84, FitBase.UINT16)); add(Fd(85, FitBase.UINT16))
            }
            // Stryd's own numbers have no standard FIT field, so they are developer fields (stored as the sensor's own integers + a scale)
            w.define(8, MSG_DEV_ID, listOf(Fd(2, FitBase.UINT16), Fd(1, FitBase.UINT8, 16), Fd(3, FitBase.UINT8)))
            w.define(9, MSG_FIELD_DESC, listOf(Fd(0, FitBase.UINT8), Fd(1, FitBase.UINT8), Fd(2, FitBase.UINT8), Fd(3, FitBase.STRING, 24), Fd(8, FitBase.STRING, 12), Fd(6, FitBase.UINT8), Fd(14, FitBase.UINT16)))
            w.define(3, MSG_RECORD, rec, (0..5).map { Dfd(it, FitBase.UINT16, 0) })
            w.define(4, MSG_HRV, listOf(Fd(0, FitBase.UINT16, 10)))
            val lapF = ArrayList<Fd>().apply {
                add(Fd(254, FitBase.UINT16)); add(Fd(253, FitBase.UINT32)); add(Fd(0, FitBase.ENUM)); add(Fd(1, FitBase.ENUM)); add(Fd(2, FitBase.UINT32))
                add(Fd(7, FitBase.UINT32)); add(Fd(8, FitBase.UINT32)); add(Fd(9, FitBase.UINT32)); add(Fd(110, FitBase.UINT32)); add(Fd(111, FitBase.UINT32))
                add(Fd(15, FitBase.UINT8)); add(Fd(16, FitBase.UINT8)); add(Fd(17, FitBase.UINT8)); add(Fd(19, FitBase.UINT16)); add(Fd(25, FitBase.ENUM))
                if (hasGps) add(Fd(21, FitBase.UINT16))
            }
            w.define(5, MSG_LAP, lapF)
            val sesF = ArrayList<Fd>().apply {
                add(Fd(254, FitBase.UINT16)); add(Fd(253, FitBase.UINT32)); add(Fd(0, FitBase.ENUM)); add(Fd(1, FitBase.ENUM)); add(Fd(2, FitBase.UINT32))
                add(Fd(5, FitBase.ENUM)); add(Fd(6, FitBase.ENUM)); add(Fd(7, FitBase.UINT32)); add(Fd(8, FitBase.UINT32)); add(Fd(9, FitBase.UINT32))
                add(Fd(124, FitBase.UINT32)); add(Fd(125, FitBase.UINT32)); add(Fd(16, FitBase.UINT8)); add(Fd(17, FitBase.UINT8)); add(Fd(18, FitBase.UINT8))
                add(Fd(20, FitBase.UINT16)); add(Fd(25, FitBase.UINT16)); add(Fd(26, FitBase.UINT16))
                if (hasGps) add(Fd(22, FitBase.UINT16))
            }
            w.define(6, MSG_SESSION, sesF)
            w.define(7, MSG_ACTIVITY, listOf(Fd(253, FitBase.UINT32), Fd(0, FitBase.UINT32), Fd(1, FitBase.UINT16), Fd(2, FitBase.ENUM), Fd(3, FitBase.ENUM), Fd(4, FitBase.ENUM), Fd(5, FitBase.UINT32)))

            // ---- file_id, device_info x3, timer start
            w.data(0, 4L, 255L, 0L, fitTs(startMs), "IMS Kompakt")
            w.data(8, 255L, List(16) { (0x49 + it).toLong() }, 0L)           // developer_data_id: index 0 = IMS Run Logger
            for ((i, d) in listOf(Triple("Form Power", "W", 1), Triple("Leg Spring Stiffness", "kN/m", 8), Triple("Impact Loading Rate", "bw/s", 1),
                    Triple("Air Power", "W", 1), Triple("Stryd Humidity", "%", 4), Triple("Stryd Temperature", "C", 100)).withIndex())
                w.data(9, 0L, i.toLong(), 0x84L, d.first, d.second, d.third.toLong(), 20L)
            val order = listOf("phone", "h10", "stryd")
            for ((idx, role) in order.withIndex()) {
                val d = devices[role] ?: Dev(role, null, null, null, null, null)
                val name = d.name ?: when (role) { "phone" -> "IMS Kompakt"; "h10" -> "Polar H10"; else -> "Stryd" }
                val mfr = d.mfr ?: if (role == "h10") 123 else 255
                w.data(1, fitTs(startMs), idx.toLong(), mfr.toLong(), serialOf(d.serial), swVersion(d.fw), if (role == "phone") 5L else 3L, name)
            }
            w.data(2, fitTs(startMs), 0L, 0L, 0L)    // timer start

            // ---- pass 2: stream events
            val dist = DualDistance()
            var hr: Int? = null; var hrT = 0L
            // One or two Stryd pods ("stryd", "stryd2"): the record uses the average of the pods that are talking.
            class Pod { var cad: Int? = null; var cadT = 0L; var spd: Double? = null; var spdT = 0L; var pw: Int? = null; var pwT = 0L
                var dyn: Parsers.DynA? = null; var dynT = 0L; var vr: Int? = null; var vrT = 0L }
            val pods = HashMap<String, Pod>()
            fun pod(role: String?) = pods.getOrPut(if (role == "stryd2") "stryd2" else "stryd") { Pod() }
            var lat: Double? = null; var lon: Double? = null; var alt: Double? = null; var gpsT = 0L
            val pendingRr = ArrayList<Int>()
            var curSec = 0L           // second index currently being collected
            var paused = false; var pausedSince = 0L; var pausedTotal = 0L
            var records = 0; var laps = 0; var hrvVals = 0
            val lap = Acc(); val ses = Acc()
            lap.reset(startMs, 0.0); ses.reset(startMs, 0.0)
            var lastAlt: Double? = null

            fun closeLap(endMs: Long, last: Boolean) {
                val elapsed = (endMs - lap.startMs).coerceAtLeast(0)
                val timer = lap.secs * 1000L
                val d = (dist.meters - lap.startDist).coerceAtLeast(0.0)
                val avgSpd = if (timer > 0) d / (timer / 1000.0) else 0.0
                val vals = ArrayList<Any?>().apply {
                    add(laps.toLong()); add(fitTs(endMs)); add(9L); add(1L); add(fitTs(lap.startMs))
                    add(elapsed); add(timer); add(Math.round(d * 100)); add(Math.round(avgSpd * 1000)); add(Math.round(lap.spdMax * 1000))
                    add(if (lap.hrN > 0) lap.hrSum / lap.hrN else null); add(if (lap.hrN > 0) lap.hrMax.toLong() else null)
                    add(if (lap.cadN > 0) lap.cadSum / lap.cadN else null); add(if (lap.pwN > 0) lap.pwSum / lap.pwN else null); add(1L)
                    if (hasGps) add(Math.round(lap.ascent))
                }
                w.data(5, *vals.toTypedArray())
                laps++
                if (!last) lap.reset(endMs, dist.meters)
            }

            fun emitRecord(sec: Long) {
                val secStart = startMs + sec * 1000; val secEnd = secStart + 1000
                fun fresh(t: Long) = secEnd - t <= STALE_MS
                val h = if (hr != null && fresh(hrT)) hr else null
                val c = pods.values.filter { it.cad != null && fresh(it.cadT) }.map { it.cad!! }.let { if (it.isEmpty()) null else Math.round(it.average()).toInt() }
                val s = pods.values.filter { it.spd != null && fresh(it.spdT) }.map { it.spd!! }.let { if (it.isEmpty()) null else it.average() }
                val p = pods.values.filter { it.pw != null && fresh(it.pwT) }.map { it.pw!! }.let { if (it.isEmpty()) null else Math.round(it.average()).toInt() }
                val fc = c?.let { it to 0 }          // log value is already strides/min, which is what FIT wants
                // Stryd running dynamics: pods that are moving and recent; two pods are averaged, and also give a left/right balance
                val dp = pods.entries.filter { val d = it.value.dyn; d != null && d.moving && fresh(it.value.dynT) }
                fun avgD(f: (Parsers.DynA) -> Double): Double? = if (dp.isEmpty()) null else dp.map { f(it.value.dyn!!) }.average()
                val gct = avgD { it.gctMs.toDouble() }; val vo = avgD { it.voMm.toDouble() }
                val vrs = pods.values.filter { it.vr != null && fresh(it.vrT) }.map { it.vr!! }; val vr = if (vrs.isEmpty()) null else vrs.average()
                val gl = pods["stryd"]?.takeIf { it.dyn?.moving == true && fresh(it.dynT) }?.dyn?.gctMs
                val gr = pods["stryd2"]?.takeIf { it.dyn?.moving == true && fresh(it.dynT) }?.dyn?.gctMs
                val stepMm = if (c != null && c > 0 && s != null && s > 0.3) s * 300000.0 / c else null     // metres per step x 1000 x 10 (scale 10)
                val vals = ArrayList<Any?>()
                vals.add(fitTs(secStart))
                if (hasGps) {
                    val g = lat != null && lon != null && fresh(gpsT)
                    vals.add(if (g) Math.round(lat!! * 2147483648.0 / 180.0) else null)
                    vals.add(if (g) Math.round(lon!! * 2147483648.0 / 180.0) else null)
                    vals.add(if (g && alt != null) Math.round((alt!! + 500.0) * 5.0).coerceAtLeast(0) else null)
                }
                vals.add(h?.toLong()); vals.add(fc?.first?.toLong()); vals.add(Math.round(dist.meters * 100)); vals.add(p?.toLong())
                vals.add(fc?.second?.toLong()); vals.add(s?.let { Math.round(it * 1000) })
                // Left/right balance from the two pods' power (FIT: bit 7 set = value is the RIGHT share, in percent).
                val pl = pods["stryd"]?.takeIf { it.pw != null && fresh(it.pwT) }?.pw; val pr = pods["stryd2"]?.takeIf { it.pw != null && fresh(it.pwT) }?.pw
                vals.add(if (pl != null && pr != null && pl + pr > 0) (0x80 or Math.round(pr * 100.0 / (pl + pr)).toInt()).toLong() else null)
                vals.add(vo?.let { Math.round(it * 10) }); vals.add(if (gct != null && c != null && c > 0) Math.round(gct * c / 6.0) else null)
                vals.add(gct?.let { Math.round(it * 10) }); vals.add(vr?.let { Math.round(it) })
                vals.add(if (gl != null && gr != null) Math.round(gl * 10000.0 / (gl + gr)) else null)       // left share of ground contact, % x100 (TODO-VERIFY which side Garmin calls 100%)
                vals.add(stepMm?.let { Math.round(it) })
                vals.add(avgD { it.formPowerW.toDouble() }?.let { Math.round(it) }); vals.add(avgD { it.lssX8.toDouble() }?.let { Math.round(it) })
                vals.add(avgD { it.impactLoading.toDouble() }?.let { Math.round(it) }); vals.add(avgD { it.airPowerW.toDouble() }?.let { Math.round(it) })
                val ha = pods.values.filter { it.dyn != null && fresh(it.dynT) }
                vals.add(if (ha.isEmpty()) null else Math.round(ha.map { it.dyn!!.humidityX4 }.average())); vals.add(if (ha.isEmpty()) null else Math.round(ha.map { it.dyn!!.tempX100 }.average()))
                w.data(3, *vals.toTypedArray())
                records++
                // HRV: every RR since the previous record, in order, up to 5 per message
                var i = 0
                while (i < pendingRr.size) {
                    val chunk = pendingRr.subList(i, minOf(i + 5, pendingRr.size)).map { it.toLong().coerceIn(0, 65534) }
                    // RR is kept in ms; FIT hrv.time is seconds with scale 1000, i.e. ms as-is
                    w.data(4, chunk); hrvVals += chunk.size; i += 5
                }
                pendingRr.clear()
                for (a in arrayOf(lap, ses)) {
                    a.secs++
                    if (h != null) { a.hrSum += h; a.hrN++; if (h > a.hrMax) a.hrMax = h }
                    if (fc != null) { a.cadSum += fc.first; a.cadN++ }
                    if (p != null) { a.pwSum += p; a.pwN++ }
                    if (s != null && s > a.spdMax) a.spdMax = s
                }
                val a = alt
                if (hasGps && a != null && fresh(gpsT)) {
                    val la = lastAlt
                    if (la == null) lastAlt = a
                    else if (a - la >= 3.0) { lap.ascent += a - la; ses.ascent += a - la; lastAlt = a }
                    else if (la - a >= 3.0) lastAlt = a
                }
            }

            fun advanceTo(ms: Long) {
                val target = ((ms - startMs) / 1000).coerceAtLeast(0)
                while (curSec < target) { if (!paused) emitRecord(curSec); curSec++ }
            }

            RunLogReader.forEach(jsonl) { e ->
                val ms = fitMs(e.m)
                advanceTo(ms)
                when (e.k) {
                    "hr" -> {
                        e.f.int("bpm")?.let { if (it in 1..254) { hr = it; hrT = ms } }
                        (e.f["rr"] as? List<*>)?.forEach { v -> (v as? Number)?.let { pendingRr.add(it.toInt()) } }
                    }
                    "rsc" -> {
                        val role = e.f.str("dev"); val pd = pod(role)
                        val sp = e.f.num("spd"); if (sp != null) { pd.spd = sp; pd.spdT = ms }
                        e.f.int("cad")?.let { pd.cad = it; pd.cadT = ms }
                        dist.onRsc(if (role == "stryd2") "stryd2" else "stryd", ms, sp ?: 0.0, e.f.num("dist"))
                    }
                    "power" -> e.f.int("w")?.let { if (it >= 0) { val pd = pod(e.f.str("dev")); pd.pw = it; pd.pwT = ms } }
                    // Power is kept as the sensor's raw Cycling Power packet (0x2A63) in the log; decode it here.
                    "raw" -> {
                        val chr = e.f.str("chr") ?: ""
                        if (chr.startsWith("00002a63")) e.f.str("hex")?.let { h ->
                            Parsers.power(Parsers.hexToBytes(h))?.let { if (it.watts >= 0) { val pd = pod(e.f.str("dev")); pd.pw = it.watts; pd.pwT = ms } }
                        } else if (chr.startsWith("7e78aa19")) e.f.str("hex")?.let { h ->
                            val bytes = Parsers.hexToBytes(h); val pd = pod(e.f.str("dev"))
                            Parsers.strydDynA(bytes)?.let { pd.dyn = it; pd.dynT = ms }
                            Parsers.strydVerticalRatioX100(bytes)?.let { pd.vr = it; pd.vrT = ms }
                        }
                    }
                    "gps" -> { lat = e.f.num("lat"); lon = e.f.num("lon"); alt = e.f.num("alt"); gpsT = ms }
                    "lap" -> closeLap(ms, false)
                    "event" -> when (e.f.str("e")) {
                        "pause" -> if (!paused) { paused = true; pausedSince = ms; w.data(2, fitTs(ms), 0L, 4L, 0L) }
                        "resume" -> if (paused) {
                            paused = false; pausedTotal += ms - pausedSince
                            // keep second grid aligned: skip the paused seconds without records
                            curSec = ((ms - startMs) / 1000).coerceAtLeast(curSec)
                            w.data(2, fitTs(ms), 0L, 0L, 0L)
                        }
                    }
                }
            }
            // Finish: emit the last (possibly partial) second, then laps, stop, session, activity.
            val endMs = fitMs(lastM)
            advanceTo(endMs + 1000)
            if (lap.secs > 0 || laps == 0) closeLap(endMs, true)
            val elapsed = (endMs - startMs).coerceAtLeast(0)
            val timer = ses.secs * 1000L
            val totalD = dist.meters
            val avgSpd = if (timer > 0) totalD / (timer / 1000.0) else 0.0
            w.data(2, fitTs(endMs), 0L, 4L, 0L)   // timer stop (all)
            val sv = ArrayList<Any?>().apply {
                add(0L); add(fitTs(endMs)); add(8L); add(1L); add(fitTs(startMs)); add(1L); add(0L)
                add(elapsed); add(timer); add(Math.round(totalD * 100)); add(Math.round(avgSpd * 1000)); add(Math.round(ses.spdMax * 1000))
                add(if (ses.hrN > 0) ses.hrSum / ses.hrN else null); add(if (ses.hrN > 0) ses.hrMax.toLong() else null)
                add(if (ses.cadN > 0) ses.cadSum / ses.cadN else null); add(if (ses.pwN > 0) ses.pwSum / ses.pwN else null)
                add(0L); add(laps.toLong())
                if (hasGps) add(Math.round(ses.ascent))
            }
            w.data(6, *sv.toTypedArray())
            w.data(7, fitTs(endMs), timer, 1L, 0L, 26L, 1L, fitTs(endMs) + tzOffsetSeconds)
            return Result(records, laps, hrvVals, totalD, timer, startMs, skipped, hasGps, if (ses.hrN > 0) (ses.hrSum / ses.hrN).toInt() else null)
        }
    }

    private fun serialOf(s: String?): Long? {
        val t = s?.trim() ?: return null
        val v = t.toLongOrNull() ?: return null
        return if (v in 1..0xFFFFFFFEL) v else null
    }

    private fun swVersion(fw: String?): Long? {
        val m = Regex("(\\d+)\\.(\\d+)").find(fw ?: return null) ?: return null
        return m.groupValues[1].toLong() * 100 + m.groupValues[2].toLong().coerceAtMost(99)
    }
}

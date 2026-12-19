package org.ims.runlogger.core

import java.io.File

/**
 * One value per second of a finished run, rebuilt from the .raw.jsonl (same timing rules as the .fit file:
 * a value goes stale after 5 s, paused seconds are skipped). Used by the in-app run viewer.
 * Missing values: hr/cad/pw = -1, speed = NaN.
 */
class RunSeries(
    val startMs: Long,
    val hr: IntArray, val speed: DoubleArray,
    val cad: IntArray, val cadL: IntArray, val cadR: IntArray,
    val pw: IntArray, val pwL: IntArray, val pwR: IntArray,
    val dist: DoubleArray,
    val rr: IntArray,
    val twoPods: Boolean,
    val metrics: List<Metric> = emptyList(),
) {
    /** A Stryd running-dynamics metric: average of the pods that are moving, plus each foot (NaN = no data). */
    class Metric(val key: String, val name: String, val unit: String, val decimals: Int, val avg: DoubleArray, val l: DoubleArray, val r: DoubleArray) {
        fun mean(a: DoubleArray = avg): Double? { var s = 0.0; var c = 0; for (v in a) if (!v.isNaN()) { s += v; c++ }; return if (c > 0) s / c else null }
    }
    fun metric(key: String) = metrics.firstOrNull { it.key == key }
    val n: Int get() = hr.size

    companion object {
        private const val STALE_MS = 5000L

        fun build(jsonl: File): RunSeries {
            var firstT = -1L; var firstM = 0L
            RunLogReader.forEach(jsonl) { e -> if (firstT < 0) { firstT = e.t; firstM = e.m } }
            require(firstT >= 0) { "empty run log" }
            val hr = ArrayList<Int>(); val sp = ArrayList<Double>()
            val cad = ArrayList<Int>(); val cL = ArrayList<Int>(); val cR = ArrayList<Int>()
            val pw = ArrayList<Int>(); val pL = ArrayList<Int>(); val pR = ArrayList<Int>()
            val ds = ArrayList<Double>(); val rrs = ArrayList<Int>()
            val defs: List<Triple<String, Triple<String, String, Int>, (Parsers.DynA?, Int?) -> Double?>> = listOf(
                Triple("gct", Triple("Ground contact time", "ms", 0)) { a, _ -> a?.takeIf { it.moving }?.gctMs?.toDouble() },
                Triple("vo", Triple("Vertical oscillation", "mm", 0)) { a, _ -> a?.takeIf { it.moving }?.voMm?.toDouble() },
                Triple("fp", Triple("Form power", "W", 0)) { a, _ -> a?.takeIf { it.moving }?.formPowerW?.toDouble() },
                Triple("lss", Triple("Leg spring stiffness", "kN/m", 1)) { a, _ -> a?.takeIf { it.moving }?.lssKnPerM },
                Triple("ilr", Triple("Impact loading rate", "bw/s", 0)) { a, _ -> a?.takeIf { it.moving }?.impactLoading?.toDouble() },
                Triple("vr", Triple("Vertical ratio", "%", 2)) { _, v -> v?.let { it / 100.0 } },
                Triple("air", Triple("Air power", "W", 0)) { a, _ -> a?.takeIf { it.moving }?.airPowerW?.toDouble() },
                Triple("hum", Triple("Humidity", "%", 0)) { a, _ -> a?.humidityPct },
                Triple("temp", Triple("Temperature (pod)", "C", 1)) { a, _ -> a?.tempC },
            )
            val mAvg = defs.map { ArrayList<Double>() }; val mL = defs.map { ArrayList<Double>() }; val mR = defs.map { ArrayList<Double>() }
            class Pod { var cad: Int? = null; var cadT = 0L; var spd: Double? = null; var spdT = 0L; var pw: Int? = null; var pwT = 0L
                var dyn: Parsers.DynA? = null; var dynT = 0L; var vr: Int? = null; var vrT = 0L }
            val pods = HashMap<String, Pod>()
            fun pod(role: String?) = pods.getOrPut(if (role == "stryd2") "stryd2" else "stryd") { Pod() }
            val dist = DualDistance()
            var h: Int? = null; var hT = 0L
            var curSec = 0L; var paused = false
            fun fitMs(m: Long) = m - firstM
            fun emit(sec: Long) {
                val end = sec * 1000 + 1000
                fun fresh(t: Long) = end - t <= STALE_MS
                hr.add(if (h != null && fresh(hT)) h!! else -1)
                val s = pods.values.filter { it.spd != null && fresh(it.spdT) }.map { it.spd!! }
                sp.add(if (s.isEmpty()) Double.NaN else s.average())
                val c = pods.values.filter { it.cad != null && fresh(it.cadT) }.map { it.cad!! }
                cad.add(if (c.isEmpty()) -1 else Math.round(c.average() * 2).toInt())      // log is strides/min; show steps/min
                val p = pods.values.filter { it.pw != null && fresh(it.pwT) }.map { it.pw!! }
                pw.add(if (p.isEmpty()) -1 else Math.round(p.average()).toInt())
                val l = pods["stryd"]; val r = pods["stryd2"]
                cL.add(if (l?.cad != null && fresh(l.cadT)) l.cad!! * 2 else -1); cR.add(if (r?.cad != null && fresh(r.cadT)) r.cad!! * 2 else -1)
                pL.add(if (l?.pw != null && fresh(l.pwT)) l.pw!! else -1); pR.add(if (r?.pw != null && fresh(r.pwT)) r.pw!! else -1)
                ds.add(dist.meters)
                for ((k, d) in defs.withIndex()) {
                    fun v(pd: Pod?): Double? = if (pd == null) null else d.third(if (fresh(pd.dynT)) pd.dyn else null, if (fresh(pd.vrT)) pd.vr else null)
                    val vl = v(pods["stryd"]); val vr2 = v(pods["stryd2"])
                    mL[k].add(vl ?: Double.NaN); mR[k].add(vr2 ?: Double.NaN)
                    val both = listOfNotNull(vl, vr2)
                    mAvg[k].add(if (both.isEmpty()) Double.NaN else both.average())
                }
            }
            fun advance(ms: Long) {
                val target = (ms / 1000).coerceAtLeast(0)
                while (curSec < target) { if (!paused) emit(curSec); curSec++ }
            }
            var lastMs = 0L
            RunLogReader.forEach(jsonl) { e ->
                val ms = fitMs(e.m); if (ms > lastMs) lastMs = ms
                advance(ms)
                when (e.k) {
                    "hr" -> {
                        e.f.int("bpm")?.let { if (it in 1..254) { h = it; hT = ms } }
                        (e.f["rr"] as? List<*>)?.forEach { v -> (v as? Number)?.let { rrs.add(it.toInt()) } }
                    }
                    "rsc" -> {
                        val role = e.f.str("dev"); val pd = pod(role)
                        val s = e.f.num("spd"); if (s != null) { pd.spd = s; pd.spdT = ms }
                        e.f.int("cad")?.let { pd.cad = it; pd.cadT = ms }
                        dist.onRsc(if (role == "stryd2") "stryd2" else "stryd", ms, s ?: 0.0, e.f.num("dist"))
                    }
                    "power" -> e.f.int("w")?.let { if (it >= 0) { val pd = pod(e.f.str("dev")); pd.pw = it; pd.pwT = ms } }
                    "raw" -> if (e.f.str("chr")?.startsWith("00002a63") == true) e.f.str("hex")?.let { x ->
                        Parsers.power(Parsers.hexToBytes(x))?.let { if (it.watts >= 0) { val pd = pod(e.f.str("dev")); pd.pw = it.watts; pd.pwT = ms } }
                    } else if (e.f.str("chr")?.startsWith("7e78aa19") == true) e.f.str("hex")?.let { x ->
                        val bytes = Parsers.hexToBytes(x); val pd = pod(e.f.str("dev"))
                        Parsers.strydDynA(bytes)?.let { pd.dyn = it; pd.dynT = ms }
                        Parsers.strydVerticalRatioX100(bytes)?.let { pd.vr = it; pd.vrT = ms }
                    }
                    "event" -> when (e.f.str("e")) {
                        "pause" -> paused = true
                        "resume" -> if (paused) { paused = false; curSec = (ms / 1000).coerceAtLeast(curSec) }
                    }
                }
            }
            advance(lastMs + 1000)
            return RunSeries(firstT, hr.toIntArray(), sp.toDoubleArray(), cad.toIntArray(), cL.toIntArray(), cR.toIntArray(),
                pw.toIntArray(), pL.toIntArray(), pR.toIntArray(), ds.toDoubleArray(), rrs.toIntArray(), pods.containsKey("stryd2"),
                defs.mapIndexed { k, d -> Metric(d.first, d.second.first, d.second.second, d.second.third, mAvg[k].toDoubleArray(), mL[k].toDoubleArray(), mR[k].toDoubleArray()) })
        }

        /** Moving average over `w` seconds, ignoring gaps; NaN where the whole window is empty. */
        fun smooth(a: DoubleArray, w: Int): DoubleArray {
            val out = DoubleArray(a.size) { Double.NaN }; val half = w / 2
            for (i in a.indices) {
                var s = 0.0; var c = 0
                for (j in maxOf(0, i - half)..minOf(a.size - 1, i + half)) if (!a[j].isNaN()) { s += a[j]; c++ }
                if (c > 0) out[i] = s / c
            }
            return out
        }
    }

    fun asDoubles(a: IntArray) = DoubleArray(a.size) { if (a[it] < 0) Double.NaN else a[it].toDouble() }

    /** One row of the split table. */
    class SplitRow(val number: Int, val distM: Double, val timeS: Double, val hr: Int?, val power: Int?, val cadence: Int?, val partial: Boolean, val gct: Int? = null)

    private fun avg(a: IntArray, lo: Int, hi: Int): Int? {
        var s = 0L; var c = 0
        for (i in lo until minOf(hi, a.size)) if (a[i] >= 0) { s += a[i]; c++ }
        return if (c > 0) Math.round(s.toDouble() / c).toInt() else null
    }

    /** Splits by `unitM` metres (1609.344 = miles, 1000 = km). Times are interpolated at the exact boundary. */
    fun splits(unitM: Double): List<SplitRow> {
        val out = ArrayList<SplitRow>()
        if (n < 2) return out
        var next = unitM; var prevT = 0.0; var number = 1
        fun row(t0: Double, t1: Double, d: Double, partial: Boolean) {
            val lo = Math.ceil(t0).toInt(); var hi = Math.ceil(t1).toInt(); if (hi <= lo) hi = lo + 1
            out.add(SplitRow(number++, d, t1 - t0, avg(hr, lo, hi), avg(pw, lo, hi), avg(cad, lo, hi), partial, metric("gct")?.let { m -> var sm = 0.0; var c = 0; for (i in lo until minOf(hi, n)) if (!m.avg[i].isNaN()) { sm += m.avg[i]; c++ }; if (c > 0) Math.round(sm / c).toInt() else null }))
        }
        for (i in 1 until n) {
            while (dist[i] >= next && dist[i] > dist[i - 1]) {
                val t = (i - 1) + (next - dist[i - 1]) / (dist[i] - dist[i - 1])
                row(prevT, t, unitM, false); prevT = t; next += unitM
            }
        }
        val rest = dist[n - 1] - (next - unitM)
        if (rest >= unitM * 0.02) row(prevT, (n - 1).toDouble(), rest, true)
        return out
    }

    class Summary(
        val durationS: Int, val distM: Double, val avgSpeed: Double, val maxSpeed: Double,
        val avgHr: Int?, val maxHr: Int?, val minHr: Int?,
        val avgPower: Int?, val maxPower: Int?, val avgPowerL: Int?, val avgPowerR: Int?,
        val avgCad: Int?, val avgCadL: Int?, val avgCadR: Int?,
        val balanceRightPct: Int?, val rmssd: Int?,
    )

    fun summary(): Summary {
        val dur = maxOf(0, n - 1)
        val d = if (n > 0) dist[n - 1] else 0.0
        val sm = smooth(speed, 5); val pm = smooth(asDoubles(pw), 5)
        var hrMax: Int? = null; var hrMin: Int? = null
        for (v in hr) if (v >= 0) { if (hrMax == null || v > hrMax) hrMax = v; if (hrMin == null || v < hrMin) hrMin = v }
        var rs = 0.0; var ls = 0.0
        for (i in 0 until n) if (pwL[i] >= 0 && pwR[i] >= 0) { rs += pwR[i]; ls += pwL[i] }
        // RMSSD over clean beat pairs only (skips jumps over 20%, which are usually missed or extra beats)
        var sq = 0.0; var c = 0
        for (i in 1 until rr.size) {
            val a = rr[i - 1]; val b = rr[i]
            if (a in 300..2000 && b in 300..2000 && Math.abs(b - a) <= a * 0.2) { sq += (b - a).toDouble() * (b - a); c++ }
        }
        return Summary(dur, d, if (dur > 0) d / dur else 0.0, sm.filter { !it.isNaN() }.maxOrNull() ?: 0.0,
            avg(hr, 0, n), hrMax, hrMin,
            avg(pw, 0, n), pm.filter { !it.isNaN() }.maxOrNull()?.let { Math.round(it).toInt() }, avg(pwL, 0, n), avg(pwR, 0, n),
            avg(cad, 0, n), avg(cadL, 0, n), avg(cadR, 0, n),
            if (rs + ls > 0) Math.round(rs * 100 / (rs + ls)).toInt() else null,
            if (c > 0) Math.round(Math.sqrt(sq / c)).toInt() else null)
    }
}

package org.ims.runlogger.core

enum class Units(val label: String, val metersPer: Double) {
    MILES("mi", 1609.344), KM("km", 1000.0);
    fun fromMeters(m: Double) = m / metersPer
}

object Fmt {
    /** 3725 s -> "1:02:05"; 125 s -> "2:05". */
    fun clock(totalSeconds: Long, forceHours: Boolean = false): String {
        val s = totalSeconds.coerceAtLeast(0)
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        return if (h > 0 || forceHours) String.format("%d:%02d:%02d", h, m, sec) else String.format("%d:%02d", m, sec)
    }
    /** Pace as m:ss per unit, from speed in m/s. Returns "--" when standing still. */
    fun pace(speedMps: Double?, u: Units): String {
        if (speedMps == null || speedMps < 0.3) return "--"
        val sec = Math.round(u.metersPer / speedMps)
        return clock(sec)
    }
    fun distance(meters: Double, u: Units): String = String.format(java.util.Locale.US, "%.2f", u.fromMeters(meters))
}

data class SplitSample(val timerMs: Long, val distM: Double, val hr: Int? = null, val power: Int? = null, val cadenceSpm: Int? = null)

data class Split(
    val number: Int,
    val totalDistM: Double,
    val timerMs: Long,        // moving time at the split point
    val splitMs: Long,
    val splitDistM: Double,
    val avgHr: Int?,
    val avgPower: Int?,
    val currentHr: Int?,
    val cadenceSpm: Int?,
)

/** Fires once for every boundary crossed. Several boundaries in one update (sensor gap) give several splits, times interpolated. */
class SplitDetector(private val byDistanceM: Double?, private val byTimeMs: Long?) {
    init { require((byDistanceM != null) != (byTimeMs != null)) { "choose distance or time" } }
    private var prev: SplitSample? = null
    private var number = 0
    private var lastBoundaryTimer = 0L
    private var lastBoundaryDist = 0.0
    private var hrSum = 0L; private var hrN = 0; private var pwSum = 0L; private var pwN = 0

    fun onSample(s: SplitSample): List<Split> {
        val p = prev
        prev = s
        if (p == null) { acc(s); return emptyList() }
        if (s.distM < p.distM || s.timerMs < p.timerMs) { return emptyList() }   // went backwards: ignore sample
        acc(s)
        val out = ArrayList<Split>()
        var first = true
        while (true) {
            val nextNum = number + 1
            val bTimer: Long; val bDist: Double
            if (byDistanceM != null) {
                bDist = nextNum * byDistanceM
                if (s.distM < bDist) break
                val span = s.distM - p.distM
                bTimer = if (span <= 0) s.timerMs else p.timerMs + Math.round((bDist - p.distM) / span * (s.timerMs - p.timerMs))
            } else {
                bTimer = nextNum * byTimeMs!!
                if (s.timerMs < bTimer) break
                val span = s.timerMs - p.timerMs
                bDist = if (span <= 0) s.distM else p.distM + (bTimer - p.timerMs).toDouble() / span * (s.distM - p.distM)
            }
            out.add(Split(
                number = nextNum, totalDistM = bDist, timerMs = bTimer,
                splitMs = bTimer - lastBoundaryTimer, splitDistM = bDist - lastBoundaryDist,
                avgHr = if (first && hrN > 0) (hrSum / hrN).toInt() else null,
                avgPower = if (first && pwN > 0) (pwSum / pwN).toInt() else null,
                currentHr = s.hr, cadenceSpm = s.cadenceSpm,
            ))
            first = false
            number = nextNum; lastBoundaryTimer = bTimer; lastBoundaryDist = bDist
            hrSum = 0; hrN = 0; pwSum = 0; pwN = 0
        }
        return out
    }

    private fun acc(s: SplitSample) {
        s.hr?.let { hrSum += it; hrN++ }
        s.power?.let { pwSum += it; pwN++ }
    }
}

package org.ims.runlogger.core

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
private fun tmpDir(): File = java.nio.file.Files.createTempDirectory("imsrl").toFile()

class ParserTests {
    @Test fun hr8bitNoRr() { val r = Parsers.heartRate(bytes(0x00, 152))!!; assertEquals(152, r.bpm); assertTrue(r.rrMs.isEmpty()) }
    @Test fun hr16bit() { val r = Parsers.heartRate(bytes(0x01, 0x2C, 0x01))!!; assertEquals(300, r.bpm) }
    @Test fun hrMultipleRr() {
        // flags: RR present. 1024 ticks = 1000 ms, 410 ticks = 400.39 -> 400
        val r = Parsers.heartRate(bytes(0x10, 140, 0x00, 0x04, 0x9A, 0x01, 0x00, 0x02))!!
        assertEquals(listOf(1000, 400, 500), r.rrMs)
    }
    @Test fun hrEnergyFieldSkipped() {
        val r = Parsers.heartRate(bytes(0x18, 120, 0xE8, 0x03, 0x00, 0x04))!!
        assertEquals(120, r.bpm); assertEquals(listOf(1000), r.rrMs)
    }
    @Test fun hr16bitWithEnergyAndRr() {
        val r = Parsers.heartRate(bytes(0x19, 0xB4, 0x00, 0x10, 0x00, 0x00, 0x02))!!
        assertEquals(180, r.bpm); assertEquals(listOf(500), r.rrMs)
    }
    @Test fun hrTruncatedIsNullNotCrash() { assertNull(Parsers.heartRate(bytes())); assertNull(Parsers.heartRate(bytes(0x01, 5))); assertNull(Parsers.heartRate(bytes(0x08, 5, 1))) }
    @Test fun hrOddTrailingByteIgnored() { val r = Parsers.heartRate(bytes(0x10, 100, 0x00, 0x04, 0x77))!!; assertEquals(listOf(1000), r.rrMs) }

    @Test fun rscBasic() {
        val r = Parsers.rsc(bytes(0x00, 0x80, 0x03, 172))!!   // 0x0380 = 896 /256 = 3.5 m/s
        assertEquals(3.5, r.speedMps, 1e-9); assertEquals(344, r.cadenceSpm); assertNull(r.strideLengthM); assertNull(r.totalDistanceM); assertFalse(r.running)
    }
    @Test fun rscAllFlagCombos() {
        for (flags in 0..7) {
            val body = ArrayList<Int>(); body.add(flags); body.addAll(listOf(0x00, 0x01, 90))
            if (flags and 1 != 0) body.addAll(listOf(0x68, 0x01))               // stride 360 -> 3.60 m
            if (flags and 2 != 0) body.addAll(listOf(0x10, 0x27, 0x00, 0x00))   // 10000 -> 1000.0 m
            val r = Parsers.rsc(body.map { it.toByte() }.toByteArray())!!
            assertEquals(1.0, r.speedMps, 1e-9)
            assertEquals(if (flags and 1 != 0) 3.6 else null, r.strideLengthM)
            assertEquals(if (flags and 2 != 0) 1000.0 else null, r.totalDistanceM)
            assertEquals(flags and 4 != 0, r.running)
        }
    }
    @Test fun rscShortPackets() { assertNull(Parsers.rsc(bytes(0, 0, 0))); assertNull(Parsers.rsc(bytes(0x02, 0, 0, 0, 1, 2))) }

    @Test fun powerPositiveAndNegative() {
        assertEquals(228, Parsers.power(bytes(0, 0, 228, 0))!!.watts)
        assertEquals(-2, Parsers.power(bytes(0, 0, 0xFE, 0xFF))!!.watts)
        assertNull(Parsers.power(bytes(0, 0, 1)))
    }
    @Test fun cadenceConversion() {
        assertEquals(86 to 0, Parsers.fitCadence(172)); assertEquals(86 to 64, Parsers.fitCadence(173)); assertEquals(0 to 0, Parsers.fitCadence(0))
    }
}

class RealSensorPacketTests {
    private fun h(s: String) = Parsers.hexToBytes(s)
    @Test fun strydCyclingPowerFromRealLog() {
        assertEquals(34, Parsers.power(h("2000220001006602"))!!.watts)
        assertEquals(56, Parsers.power(h("200038000900 0215".replace(" ", "")))!!.watts)
        assertEquals(0, Parsers.power(h("00000000"))!!.watts)
    }
    @Test fun strydRscFromRealLog() {
        val r = Parsers.rsc(h("07790064340000000000"))!!
        assertEquals(0.47265625, r.speedMps, 1e-6); assertEquals(200, r.cadenceSpm); assertEquals(0.52, r.strideLengthM!!, 1e-9); assertEquals(0.0, r.totalDistanceM!!, 1e-9); assertTrue(r.running)
        val d = Parsers.rsc(h("079300643d000a000000"))!!
        assertEquals(1.0, d.totalDistanceM!!, 1e-9)
        val idle = Parsers.rsc(h("03000000000000000000"))!!
        assertEquals(0.0, idle.speedMps, 0.0); assertFalse(idle.running)
    }
    @Test fun h10FromRealLog() {
        assertEquals(78 to listOf(788), Parsers.heartRate(h("104e2703"))!!.let { it.bpm to it.rrMs })
        assertEquals(listOf(787, 792), Parsers.heartRate(h("104e26032b03"))!!.rrMs)
        assertEquals(81 to emptyList<Int>(), Parsers.heartRate(h("0051"))!!.let { it.bpm to it.rrMs })
    }
    @Test fun powerFromRawPacketsReachesTheFit() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); val w = JsonlWriter(log); val T = FakeRun.T0
        w.write(LogLines.event(T, 0, "start"))
        for (s in 1..10) { w.write(LogLines.raw(T + s * 1000L, s * 1000L, "stryd", "00002a63-0000-1000-8000-00805f9b34fb", Parsers.hexToBytes("2000220001006602"))) }
        w.close()
        FitBuilder.build(log, File(d, "a.fit"))
        val recs = FitDecoder.decode(File(d, "a.fit")).filter { it.global == 20 }
        assertEquals(34L, recs[5].fields[7])
    }
    @Test fun realLogIfProvided() {
        val p = System.getProperty("real.log") ?: return
        val d = tmpDir(); val r = FitBuilder.build(File(p), File(d, "real.fit"))
        FitDecoder.decode(File(d, "real.fit"))
        println("REAL LOG: records=${r.records} hrv=${r.hrvValues} dist=${r.distanceM} m avgHr=${r.avgHr} timer=${r.timerMs / 1000}s")
        val recs = FitDecoder.decode(File(d, "real.fit")).filter { it.global == 20 }
        println("REAL LOG power values seen: " + recs.mapNotNull { (it.fields[7] as? Long)?.takeIf { v -> v != 0xFFFFL } }.distinct().sorted())
    }
}

class TwoStrydTests {
    @Test fun followsOnePodAndFailsOverWithoutLosingDistance() {
        val d = DualDistance()
        for (s in 0..100) { d.onRsc("stryd", s * 1000L, 3.0, s * 3.0); d.onRsc("stryd2", s * 1000L, 3.0, s * 3.0 + 2.0) }
        assertEquals(300.0, d.meters, 1e-9)               // only the first pod counts while it is alive
        for (s in 101..140) d.onRsc("stryd2", s * 1000L, 3.0, s * 3.0 + 2.0)   // first pod went quiet at 100 s
        assertEquals(300.0 + 40 * 3.0, d.meters, 1e-9)    // the 40 s the second pod covered are all counted
        d.onRsc("stryd2", 141_000L, 3.0, 141 * 3.0 + 2.0)
        assertEquals(300.0 + 41 * 3.0, d.meters, 1e-9)
    }
    @Test fun secondPodOnlyWorks() {
        val d = DualDistance(); for (s in 0..10) d.onRsc("stryd2", s * 1000L, 3.0, s * 3.0)
        assertEquals(30.0, d.meters, 1e-9)
    }
    @Test fun fitAveragesTwoPodsAndSurvivesOneMissing() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); val w = JsonlWriter(log); val T = FakeRun.T0
        w.write(LogLines.event(T, 0, "start"))
        for (s in 1..60) {
            w.write(LogLines.rsc(T + s * 1000L, s * 1000L, RscReading(3.0, 170, 1.0, s * 3.0, true), "stryd"))
            if (s <= 30) w.write(LogLines.rsc(T + s * 1000L, s * 1000L, RscReading(3.2, 174, 1.0, s * 3.2, true), "stryd2"))
            w.write(LogLines.raw(T + s * 1000L, s * 1000L, "stryd", "00002a63-0000-1000-8000-00805f9b34fb", Parsers.hexToBytes("20002800" .plus("0000"))))   // 40 W
            if (s <= 30) w.write(LogLines.raw(T + s * 1000L, s * 1000L, "stryd2", "00002a63-0000-1000-8000-00805f9b34fb", Parsers.hexToBytes("20002e000000")))   // 46 W
        }
        w.close()
        val r = FitBuilder.build(log, File(d, "a.fit"))
        val recs = FitDecoder.decode(File(d, "a.fit")).filter { it.global == 20 }
        assertEquals(43L, recs[10].fields[7])                         // both pods: (40+46)/2
        assertEquals(40L, recs[50].fields[7])                         // only the first pod left
        assertEquals(0x80L or 53L, recs[10].fields[30])                // right share 46/86 = 53%
        assertEquals(0xFFL, recs[50].fields[30])                      // no balance with one pod
        assertEquals(86L, recs[10].fields[4])                         // cadence (170+174)/2 = 172 steps = 86 strides
        assertEquals(180.0, r.distanceM, 0.01)
    }
}

class DistanceTests {
    @Test fun continuousAcrossReconnect() {
        val d = DistanceTracker()
        d.onRsc(0, 3.0, 0.0); d.onRsc(1000, 3.0, 500.0); d.onRsc(2000, 3.0, 1000.0)
        assertEquals(1000.0, d.meters, 1e-9)
        d.onRsc(60000, 3.0, 0.0)               // sensor restarted its counter
        assertEquals(1000.0, d.meters, 1e-9)
        d.onRsc(61000, 3.0, 12.5)
        assertEquals(1012.5, d.meters, 1e-9)
    }
    @Test fun noDistanceFieldIntegratesSpeed() {
        val d = DistanceTracker()
        d.onRsc(0, 4.0, null); d.onRsc(1000, 4.0, null); d.onRsc(2000, 4.0, null)
        assertEquals(8.0, d.meters, 1e-9)
    }
    @Test fun smallJitterBackwardsIsNotARestart() {
        val d = DistanceTracker(); d.onRsc(0, 3.0, 100.0); d.onRsc(1000, 3.0, 99.99)
        assertEquals(99.99, d.meters, 1e-9)
    }
}

class JsonTests {
    @Test fun roundTrip() {
        val line = LogLines.hr(1700000000000L, 5000L, 152, listOf(401, 398))
        val m = Json.parseObject(line)!!
        assertEquals("hr", m.str("k")); assertEquals(152, m.int("bpm")); assertEquals(listOf(401L, 398L), m["rr"])
    }
    @Test fun damagedLineIsNull() { assertNull(Json.parseObject("""{"t":1,"m":2,"k":"hr","bp""")); assertNull(Json.parseObject("garbage")) }
    @Test fun stringsEscaped() { val m = Json.parseObject(Json.obj("a" to "he said \"hi\"\n"))!!; assertEquals("he said \"hi\"\n", m.str("a")) }
}

/** Builds a synthetic 10-minute run. */
object FakeRun {
    const val T0 = 1_800_000_000_000L   // unix ms
    fun write(f: File, minutes: Int = 10, withReconnectGap: Boolean = true, withGps: Boolean = false, laps: List<Int> = emptyList(), clockJumpAt: Int? = null) {
        val w = JsonlWriter(f)
        fun t(sec: Double, jump: Boolean = false) = T0 + (sec * 1000).toLong() + (if (clockJumpAt != null && sec >= clockJumpAt) 3_600_000L else 0L)
        fun m(sec: Double) = 50_000L + (sec * 1000).toLong()
        w.write(LogLines.event(t(0.0), m(0.0), "start"))
        w.write(LogLines.event(t(0.0), m(0.0), "device", "role" to "phone", "name" to "IMS Kompakt"))
        w.write(LogLines.event(t(0.0), m(0.0), "device", "role" to "h10", "name" to "Polar H10", "serial" to "12345678", "fw" to "3.0.35", "mfr" to 123))
        w.write(LogLines.event(t(0.0), m(0.0), "device", "role" to "stryd", "name" to "Stryd", "fw" to "1.4"))
        var rawDist = 0.0
        val total = minutes * 60
        for (s in 1..total) {
            val sec = s.toDouble()
            w.write(LogLines.hr(t(sec), m(sec), 140 + s % 10, listOf(800 + s % 7, 805 + s % 5)))
            val gap = withReconnectGap && s in 300..310
            if (!gap) {
                if (withReconnectGap && s == 311) rawDist = 0.0     // counter restarts after reconnect
                rawDist += 3.0
                w.write(LogLines.rsc(t(sec), m(sec), RscReading(3.0, 172, 1.05, rawDist, true)))
                w.write(LogLines.power(t(sec), m(sec), 230))
            }
            if (withGps) w.write(LogLines.gps(t(sec), m(sec), 40.0 + s * 1e-5, -74.0, 20.0 + (s / 60) * 5))
            if (laps.contains(s)) w.write(LogLines.lap(t(sec), m(sec)))
        }
        w.write(LogLines.event(t(total.toDouble()), m(total.toDouble()), "stop"))
        w.close()
    }
}

class FitTests {
    @Test fun fullRunDecodesCleanly() {
        val d = tmpDir(); val log = File(d, "run.raw.jsonl"); val fit = File(d, "run.fit")
        FakeRun.write(log)
        val r = FitBuilder.build(log, fit)
        val msgs = FitDecoder.decode(fit)           // throws on any structural or CRC error
        assertEquals(0, msgs.first().global)         // file_id first
        assertEquals(4L, msgs.first().fields[0])      // type activity
        assertEquals(3, msgs.count { it.global == 23 })
        val recs = msgs.filter { it.global == 20 }
        assertEquals(r.records, recs.size)
        assertTrue("about 600 records", recs.size in 598..601)
        // timestamps strictly increasing by 1 s
        val ts = recs.map { it.fields[253] as Long }
        for (i in 1 until ts.size) assertEquals(1L, ts[i] - ts[i - 1])
        // every RR kept, in order: 2 per second x 600
        val hrv = msgs.filter { it.global == 78 }
        val vals = hrv.flatMap { (it.fields[0] as List<*>).map { v -> v as Long } }.filter { it != 0xFFFFL }
        assertEquals(1200, vals.size); assertEquals(1200, r.hrvValues)
        assertTrue(hrv.all { (it.fields[0] as List<*>).size == 5 })
        assertEquals(listOf(801L, 806L, 802L, 807L), vals.take(4))
        // cadence: 172 steps -> 86 strides
        assertEquals(86L, recs[10].fields[4]); assertEquals(0L, recs[10].fields[53])
        assertEquals(230L, recs[10].fields[7])
        // session
        val ses = msgs.single { it.global == 18 }
        assertEquals(1L, ses.fields[5])               // running
        assertEquals(230L, ses.fields[20])
        // distance: 3 m/s; 289 s before gap + restart. total counts: samples 1..299 and 311..600 (+ carried)
        assertEquals(r.distanceM * 100, (ses.fields[9] as Long).toDouble(), 1.0)
        assertTrue(msgs.last().global == 34)
    }

    @Test fun distanceContinuousThroughGap() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log)
        val r = FitBuilder.build(log, File(d, "a.fit"))
        // 299 samples before reconnect (299*3 = 897 m), 290 after (870 m): total 1767 m
        assertEquals(1767.0, r.distanceM, 0.01)
    }

    @Test fun staleValuesAreNotHeldForever() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log)
        val msgs = FitDecoder.decode(File(d, "x.fit").also { FitBuilder.build(log, it) })
        val recs = msgs.filter { it.global == 20 }
        // seconds ~ 306..309 have no stryd data for > 5 s: power should be invalid (0xFFFF)
        val lateInGap = recs[309]
        assertEquals(0xFFFFL, lateInGap.fields[7])
        val before = recs[299]
        assertEquals(230L, before.fields[7])
    }

    @Test fun lapsAreWritten() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log, laps = listOf(200, 400))
        val r = FitBuilder.build(log, File(d, "a.fit"))
        val msgs = FitDecoder.decode(File(d, "a.fit"))
        assertEquals(3, msgs.count { it.global == 19 }); assertEquals(3, r.laps)
        assertEquals(3L, msgs.single { it.global == 18 }.fields[26])
    }

    @Test fun recoveryFromKilledAppGivesSameFit() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log)
        val full = FitBuilder.build(log, File(d, "full.fit"))
        // simulate a crash: file cut mid-line, no stop event
        val all = log.readText(); val cut = all.substring(0, all.length / 2)
        val cutLog = File(d, "b.raw.jsonl"); cutLog.writeText(cut)
        val rec = FitBuilder.build(cutLog, File(d, "rec.fit"))
        FitDecoder.decode(File(d, "rec.fit"))
        assertTrue(rec.skippedLines <= 1)
        assertTrue(rec.records in 250..300); assertTrue(rec.records < full.records)
    }

    @Test fun clockJumpDoesNotBendTheRun() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log, clockJumpAt = 120)
        val msgs = FitDecoder.decode(File(d, "a.fit").also { FitBuilder.build(log, it) })
        val ts = msgs.filter { it.global == 20 }.map { it.fields[253] as Long }
        for (i in 1 until ts.size) assertEquals(1L, ts[i] - ts[i - 1])
    }

    @Test fun gpsFieldsOnlyWhenGpsRecorded() {
        val d = tmpDir()
        val a = File(d, "a.raw.jsonl"); FakeRun.write(a, minutes = 3, withGps = true)
        val ma = FitDecoder.decode(File(d, "a.fit").also { FitBuilder.build(a, it) }).filter { it.global == 20 }
        assertTrue(ma[30].fields.containsKey(0)); assertTrue((ma[30].fields[0] as Long) > 400_000_000L)
        val b = File(d, "b.raw.jsonl"); FakeRun.write(b, minutes = 3)
        val mb = FitDecoder.decode(File(d, "b.fit").also { FitBuilder.build(b, it) }).filter { it.global == 20 }
        assertFalse(mb[30].fields.containsKey(0))
    }

    @Test fun pauseStopsRecords() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl")
        val w = JsonlWriter(log); val T = FakeRun.T0
        w.write(LogLines.event(T, 0, "start"))
        for (s in 1..30) { w.write(LogLines.hr(T + s * 1000L, s * 1000L, 140, emptyList())); if (s == 10) w.write(LogLines.event(T + s * 1000L, s * 1000L, "pause")); if (s == 20) w.write(LogLines.event(T + s * 1000L, s * 1000L, "resume")) }
        w.close()
        val r = FitBuilder.build(log, File(d, "a.fit")); FitDecoder.decode(File(d, "a.fit"))
        assertTrue("about 20 s of records, got ${r.records}", r.records in 19..21)
    }

    @Test fun emptyLogRejected() { val d = tmpDir(); val f = File(d, "e.raw.jsonl"); f.writeText(""); try { FitBuilder.build(f, File(d, "e.fit")); fail() } catch (_: IllegalArgumentException) { } }

    @Test fun writeSampleForCrossCheck() {
        val out = System.getProperty("fit.sample.dir") ?: return
        val d = File(out); d.mkdirs()
        val log = File(d, "sample.raw.jsonl"); log.delete(); FakeRun.write(log, minutes = 10, laps = listOf(300), withGps = true)
        FitBuilder.build(log, File(d, "sample.fit"))
    }
}

class SyncTests {
    private class Fake(var pingStatus: Int = 200, var loginStatus: Int = 303) : Transport {
        val puts = ArrayList<String>(); var logins = 0; var failNext: IOException? = null
        var putResult: (String, Int) -> Pair<Int, Boolean> = { _, _ -> 204 to false }
        var authed = true
        override fun ping(): Int { if (pingStatus < 0) throw IOException("no route"); return if (authed) pingStatus else 401 }
        override fun login(pin: String): Int { logins++; if (loginStatus == 303) authed = true; return loginStatus }
        override fun put(name: String, file: File, sha256: String): Pair<Int, Boolean> {
            failNext?.let { failNext = null; throw it }
            if (!authed) return 401 to false
            puts.add(name); return putResult(name, puts.size)
        }
    }
    private fun setup(): Triple<File, SyncState, Fake> {
        val d = tmpDir(); File(d, "2026-12-19_080000.fit").writeText("fit"); File(d, "2026-12-19_080000.raw.jsonl").writeText("raw")
        return Triple(d, SyncState(File(d, "sync-state.json")), Fake())
    }

    @Test fun uploadsFitThenRawAndRemembers() {
        val (d, st, t) = setup()
        val r = SyncEngine(t, st, "1234", 30) { 1000L }.run(d)
        assertEquals(listOf("2026-12-19_080000.fit", "2026-12-19_080000.raw.jsonl"), t.puts)
        assertEquals(2, r.uploaded.size)
        // second run uploads nothing, and the state survives a reload from disk
        val t2 = Fake(); SyncEngine(t2, SyncState(File(d, "sync-state.json")), "1234", 30) { 2000L }.run(d)
        assertTrue(t2.puts.isEmpty())
    }
    @Test fun duplicateCountsAsConfirmed() {
        val (d, st, t) = setup(); t.putResult = { _, _ -> 200 to true }
        val r = SyncEngine(t, st, "1234", 30) { 1L }.run(d)
        assertEquals(2, r.duplicates.size); assertTrue(st.isConfirmed(File(d, "2026-12-19_080000.fit")))
    }
    @Test fun relogsInOn401() {
        val (d, st, t) = setup(); t.authed = false; t.pingStatus = 200
        val r = SyncEngine(t, st, "1234", 30) { 1L }.run(d)
        assertEquals(1, t.logins); assertEquals(2, r.uploaded.size)
    }
    @Test fun wrongPinStopsAfterOneTry() {
        val (d, st, t) = setup(); t.authed = false; t.loginStatus = 401
        val r = SyncEngine(t, st, "bad", 30) { 1L }.run(d)
        assertEquals(1, t.logins); assertEquals(SyncReport.Outcome.PIN_REJECTED, r.outcome); assertEquals("Check the IMS PIN in Settings", r.message)
        assertTrue(t.puts.isEmpty())
    }
    @Test fun notAtHomeIsSilent() {
        val (d, st, t) = setup(); t.pingStatus = -1
        assertEquals(SyncReport.Outcome.NOT_AT_HOME, SyncEngine(t, st, "1", 30) { 1L }.run(d).outcome)
    }
    @Test fun partialUploadKeepsWhatWasConfirmed() {
        val (d, st, t) = setup()
        t.putResult = { _, n -> if (n == 1) 204 to false else 500 to false }
        val r = SyncEngine(t, st, "1", 30) { 5L }.run(d)
        assertEquals(1, r.uploaded.size); assertEquals(1, r.failed.size)
        assertTrue(st.isConfirmed(File(d, "2026-12-19_080000.fit"))); assertFalse(st.isConfirmed(File(d, "2026-12-19_080000.raw.jsonl")))
        // next time only the missing one is sent
        val t2 = Fake(); SyncEngine(t2, SyncState(File(d, "sync-state.json")), "1", 30) { 9L }.run(d)
        assertEquals(listOf("2026-12-19_080000.raw.jsonl"), t2.puts)
    }
    @Test fun connectionDropMidUploadLeavesFilesAlone() {
        val (d, st, t) = setup(); t.failNext = IOException("reset")
        val r = SyncEngine(t, st, "1", 30) { 1L }.run(d)
        assertEquals(SyncReport.Outcome.NETWORK_LOST, r.outcome); assertEquals(2, d.listFiles()!!.count { it.name.startsWith("2026") })
    }
    @Test fun recordingFileIsNeverTouched() {
        val (d, st, t) = setup()
        SyncEngine(t, st, "1", 30) { 1L }.run(d, skip = setOf("2026-12-19_080000.raw.jsonl"))
        assertEquals(listOf("2026-12-19_080000.fit"), t.puts)
    }
    @Test fun deletesOnlyAfterConfirmedAndKeepDays() {
        val (d, st, t) = setup(); val day = 86_400_000L
        SyncEngine(t, st, "1", 30) { 0L }.run(d)
        SyncEngine(Fake(), st, "1", 30) { 29 * day }.run(d)
        assertEquals(2, d.listFiles()!!.count { it.name.startsWith("2026") })
        val r = SyncEngine(Fake(), st, "1", 30) { 31 * day }.run(d)
        assertEquals(2, r.deleted.size); assertEquals(0, d.listFiles()!!.count { it.name.startsWith("2026") })
    }
    @Test fun unconfirmedFilesNeverDeleted() {
        val (d, st, t) = setup(); t.pingStatus = 200; t.putResult = { _, _ -> 500 to false }
        SyncEngine(t, st, "1", 0) { 10_000_000_000L }.run(d)
        assertEquals(2, d.listFiles()!!.count { it.name.startsWith("2026") })
    }
    @Test fun changedFileIsUploadedAgain() {
        val (d, st, t) = setup(); SyncEngine(t, st, "1", 30) { 1L }.run(d)
        File(d, "2026-12-19_080000.fit").writeText("fit-rebuilt")
        val t2 = Fake(); SyncEngine(t2, st, "1", 30) { 2L }.run(d)
        assertEquals(listOf("2026-12-19_080000.fit"), t2.puts)
    }
}

class SplitTests {
    private fun feed(det: SplitDetector, speed: Double, secs: Int, startT: Long = 0, startD: Double = 0.0, hr: Int = 140, pw: Int = 200): List<Split> {
        val out = ArrayList<Split>()
        for (s in 1..secs) out += det.onSample(SplitSample(startT + s * 1000L, startD + s * speed, hr, pw, 172))
        return out
    }
    @Test fun mileSplitsAtSteadyPace() {
        val det = SplitDetector(1609.344, null)
        val sp = feed(det, 3.0, 1500)         // 4500 m -> 2 full miles
        assertEquals(2, sp.size); assertEquals(1, sp[0].number)
        assertEquals(536.4, sp[0].splitMs / 1000.0, 1.5)
        assertEquals(140, sp[0].avgHr); assertEquals(200, sp[0].avgPower)
    }
    @Test fun customDistance() {
        val det = SplitDetector(2.5 * 1609.344, null)
        assertEquals(1, feed(det, 4.0, 1100).size)    // 4400 m, boundary at 4023 m
    }
    @Test fun gapCrossesSeveralBoundariesGivesOneSplitEach() {
        val det = SplitDetector(1609.344, null)
        det.onSample(SplitSample(0, 0.0)); det.onSample(SplitSample(1000, 3.0))
        val sp = det.onSample(SplitSample(1_000_000, 5000.0))      // sensor was away
        assertEquals(listOf(1, 2, 3), sp.map { it.number })
        assertTrue(sp[0].timerMs < sp[1].timerMs && sp[1].timerMs < sp[2].timerMs)
        assertNull(sp[1].avgHr); assertNull(sp[2].avgHr)   // later splits in one gap have no average data
    }
    @Test fun timeBasedSplits() {
        val det = SplitDetector(null, 600_000L)
        val sp = feed(det, 3.0, 1300)
        assertEquals(2, sp.size); assertEquals(1800.0, sp[0].totalDistM, 3.0)
    }
    @Test fun autoPauseDoesNotCreateSplits() {
        val det = SplitDetector(100.0, null)
        det.onSample(SplitSample(0, 0.0)); val a = det.onSample(SplitSample(10_000, 90.0))
        val b = det.onSample(SplitSample(10_000, 90.0)); val c = det.onSample(SplitSample(10_000, 90.0))
        assertTrue(a.isEmpty() && b.isEmpty() && c.isEmpty())
        assertEquals(1, det.onSample(SplitSample(12_000, 110.0)).size)
    }
    @Test fun sampleGoingBackwardsIgnored() {
        val det = SplitDetector(100.0, null)
        det.onSample(SplitSample(0, 0.0)); det.onSample(SplitSample(10_000, 90.0))
        assertTrue(det.onSample(SplitSample(11_000, 50.0)).isEmpty())
        assertEquals(1, det.onSample(SplitSample(12_000, 101.0)).size)
    }
}

class SmsTests {
    private val split = Split(37, 59546.0, (6 * 3600 + 12 * 60 + 5) * 1000L, 581_000L, 1609.344, 142, 228, 143, 172)
    private val ctx = SmsContext(Units.MILES, true, phoneBatteryPct = 71)

    @Test fun exampleFromThePlan() {
        val b = SmsMessage.build(split, listOf(SmsField.SPLIT_NUMBER, SmsField.ELAPSED, SmsField.SPLIT_TIME, SmsField.HR, SmsField.SPLIT_POWER, SmsField.PHONE_BATTERY), ctx)
        assertEquals("Mi 37 | 6:12:05 | split 9:41 | HR 143 | 228W | ph 71%", b.text)
        assertTrue(b.dropped.isEmpty())
    }
    @Test fun missingDataSkippedNotDropped() {
        val b = SmsMessage.build(split.copy(currentHr = null), listOf(SmsField.SPLIT_NUMBER, SmsField.HR, SmsField.GPS_LINK), ctx)
        assertEquals("Mi 37", b.text); assertTrue(b.dropped.isEmpty())
    }
    @Test fun kilometres() {
        val b = SmsMessage.build(split, listOf(SmsField.SPLIT_NUMBER, SmsField.TOTAL_DISTANCE, SmsField.AVG_PACE), ctx.copy(units = Units.KM))
        assertEquals("Km 37 | 59.5km | avg 6:15", b.text)
    }
    @Test fun neverLongerThanOneSms() {
        val all = SmsField.values().toList()
        val c = ctx.copy(h10BatteryPct = 80, strydBatteryPct = 55, lat = 40.12345, lon = -74.12345, gpsOn = true)
        val b = SmsMessage.build(split, all, c)
        assertTrue(Gsm.septets(b.text) <= 160)
        val longName = SmsMessage.build(split, all, c)
        assertTrue(longName.text.startsWith("Mi 37"))
    }
    @Test fun lowestFieldsDroppedFirstAndReported() {
        val many = listOf(SmsField.SPLIT_NUMBER, SmsField.ELAPSED, SmsField.GPS_LINK, SmsField.SENSOR_BATTERY, SmsField.TOTAL_DISTANCE, SmsField.SPLIT_PACE, SmsField.AVG_PACE, SmsField.SPLIT_HR, SmsField.CADENCE, SmsField.HR, SmsField.SPLIT_POWER, SmsField.PHONE_BATTERY, SmsField.SPLIT_TIME)
        val c = ctx.copy(h10BatteryPct = 80, strydBatteryPct = 55, lat = 40.12345, lon = -74.12345, gpsOn = true)
        val b = SmsMessage.build(split, many, c)
        assertTrue(Gsm.septets(b.text) <= 160)
        if (b.dropped.isNotEmpty()) { assertEquals(SmsField.SPLIT_TIME, b.dropped.last()); assertTrue(b.text.startsWith("Mi 37 | 6:12:05")) }
    }
    @Test fun pipeCountsDoubleInSeptets() { assertEquals(4, Gsm.septets("a|b")); assertEquals(160, Gsm.septets("x".repeat(160))) }
    @Test fun nonGsmCharsReplaced() {
        assertEquals("It's ok - \"fine\" ?", Gsm.sanitize("It\u2019s ok \u2013 \u201Cfine\u201D \uD83D\uDE00"))
        assertTrue(Gsm.isGsm(Gsm.sanitize("caf\u00e9 \u4e2d\u6587")))
    }
    @Test fun warningListsWhatWontFit() {
        val all = SmsField.values().toList()
        val dropped = SmsMessage.warnIfTooLong(all, Units.MILES, true)
        assertTrue(dropped.isNotEmpty())
        assertTrue(SmsMessage.warnIfTooLong(listOf(SmsField.SPLIT_NUMBER, SmsField.SPLIT_TIME), Units.MILES, true).isEmpty())
    }
    @Test fun catchUpText() { assertEquals("Mi 35-36 missed: 9:40, 9:48", SmsMessage.catchUp("Mi", 35, 36, listOf(580, 588))) }

    @Test fun retryQueueSendsNewestFirstThenCatchUp() {
        val q = SmsQueue()
        q.enqueue(SmsQueue.Pending(35, "Mi 35 text", "Mi", 580)); q.enqueue(SmsQueue.Pending(36, "Mi 36 text", "Mi", 588)); q.enqueue(SmsQueue.Pending(37, "Mi 37 text", "Mi", 581))
        val plan = q.plan()
        assertEquals("Mi 37 text", plan[0].text); assertEquals("Mi 35-36 missed: 9:40, 9:48", plan[1].text)
        q.ack(plan[0].covers); assertEquals(2, q.size)
        q.failed(1000L); assertFalse(q.retryDue(1000L + 119_000)); assertTrue(q.retryDue(1000L + 120_000))
        q.ack(plan[1].covers); assertEquals(0, q.size); assertFalse(q.retryDue(10_000_000))
    }
    @Test fun singlePendingNoCatchUp() { val q = SmsQueue(); q.enqueue(SmsQueue.Pending(1, "t", "Mi", 500)); assertEquals(1, q.plan().size) }
}

class RunSeriesTests {
    @Test fun matchesFitAndSplitsAddUp() {
        val d = tmpDir(); val log = File(d, "a.raw.jsonl"); FakeRun.write(log)
        val r = FitBuilder.build(log, File(d, "a.fit"))
        val s = RunSeries.build(log)
        assertEquals(r.records, s.n)
        assertEquals(r.distanceM, s.dist[s.n - 1], 1.0)
        val sp = s.splits(1000.0)
        assertTrue(sp.size >= 2)
        assertEquals(s.dist[s.n - 1], sp.sumOf { it.distM }, 1e-6)
        assertEquals((s.n - 1).toDouble(), sp.sumOf { it.timeS }, 1e-6)
        assertEquals(1000.0, sp[0].distM, 1e-9); assertFalse(sp[0].partial)
        assertEquals(230, sp[0].power); assertEquals(172, sp[0].cadence)
        val sm = s.summary()
        assertEquals(230, sm.avgPower); assertEquals(172, sm.avgCad); assertNull(sm.balanceRightPct)
        assertTrue(sm.rmssd != null)
        val mi = s.splits(1609.344); assertEquals(sm.distM, mi.sumOf { it.distM }, 1e-6)
    }
    @Test fun twoPodsGiveLeftRightAndBalance() {
        val d = tmpDir(); val log = File(d, "b.raw.jsonl"); val w = JsonlWriter(log); val T = FakeRun.T0
        w.write(LogLines.event(T, 1000, "start"))
        for (s in 1..30) {
            val t = T + s * 1000L; val m = 1000L + s * 1000L
            w.write(LogLines.rsc(t, m, RscReading(3.0, 170, 1.0, s * 3.0, true), "stryd")); w.write(LogLines.rsc(t, m, RscReading(3.0, 174, 1.0, s * 3.0, true), "stryd2"))
            w.write(LogLines.raw(t, m, "stryd", "00002a63-0000-1000-8000-00805f9b34fb", Parsers.hexToBytes("2000c8000000"))) // 200 W
            w.write(LogLines.raw(t, m, "stryd2", "00002a63-0000-1000-8000-00805f9b34fb", Parsers.hexToBytes("20002c010000"))) // 300 W
        }
        w.close()
        val s = RunSeries.build(log); val sm = s.summary()
        assertTrue(s.twoPods); assertEquals(200, sm.avgPowerL); assertEquals(300, sm.avgPowerR); assertEquals(250, sm.avgPower)
        assertEquals(60, sm.balanceRightPct); assertEquals(170, sm.avgCadL); assertEquals(174, sm.avgCadR)
    }
}

class StrydDynamicsTests {
    // packets taken from the real 2h17m run (pod "stryd"); the Garmin file recorded gct 247, VO 63, form power 62-63, LSS ~9.6-9.9, vertical ratio ~6.0-6.1
    private val a = Parsers.hexToBytes("3233a300f7003e003f004d00a6fbffff9a040600")
    private val b = Parsers.hexToBytes("3600000058020000000000000000000000000000")
    @Test fun decodesRealPackets() {
        val d = Parsers.strydDynA(a)!!
        assertEquals(51, d.impactLoading); assertEquals(247, d.gctMs); assertEquals(62, d.voMm); assertEquals(63, d.formPowerW)
        assertEquals(9.625, d.lssKnPerM, 1e-9); assertEquals(40.75, d.humidityPct, 1e-9); assertEquals(11.78, d.tempC, 1e-9); assertEquals(6, d.airPowerW); assertTrue(d.moving)
        assertEquals(600, Parsers.strydVerticalRatioX100(b)); assertNull(Parsers.strydVerticalRatioX100(a)); assertNull(Parsers.strydDynA(b))
    }
    @Test fun stillPodGivesNoDynamics() {
        val still = Parsers.hexToBytes("32007a000000000000000000a9fcffff260b0000")
        assertFalse(Parsers.strydDynA(still)!!.moving); assertNull(Parsers.strydVerticalRatioX100(Parsers.hexToBytes("3600000000000000000000000000000000000000")))
    }
    @Test fun fitCarriesDynamicsAndBalance() {
        val d = tmpDir(); val log = File(d, "d.raw.jsonl"); val w = JsonlWriter(log); val T = FakeRun.T0
        w.write(LogLines.event(T, 1000, "start"))
        val chr = "7e78aa19-72cd-d3b8-a81f-5b7e589bea0f"
        for (s in 1..20) {
            val t = T + s * 1000L; val m = 1000L + s * 1000L
            for ((dev, hex) in listOf("stryd" to "3233a300f7003e003f004d00a6fbffff9a040600", "stryd2" to "3233a300fb003e003f004d00a6fbffff9a040600")) {
                w.write(LogLines.rsc(t, m, RscReading(3.0, 178, 1.0, s * 3.0, true), dev)); w.write(LogLines.raw(t, m, dev, chr, Parsers.hexToBytes(hex)))
                w.write(LogLines.raw(t, m, dev, chr, Parsers.hexToBytes("3600000058020000000000000000000000000000")))
            }
        }
        w.close()
        val fit = File(d, "d.fit"); FitBuilder.build(log, fit)
        val recs = FitDecoder.decode(fit).filter { it.global == 20 }
        val r = recs[10].fields
        assertEquals(620L, r[39]); assertEquals(2490L, r[41]); assertEquals(600L, r[83])           // 62 mm, (247+251)/2 = 249 ms, 6.00 %
        assertEquals(4960L, r[84])                                                                   // left share 247/(247+251) = 49.60 %
        assertEquals(63L, r[1000]); assertEquals(77L, r[1001]); assertEquals(51L, r[1002]); assertEquals(6L, r[1003])
        assertEquals(163L, r[1004]); assertEquals(1178L, r[1005])
        assertEquals(Math.round(249 * 89 / 6.0), r[40])                                              // stance % x100 from ground contact and strides/min
        assertEquals(Math.round(3.0 * 300000 / 89), r[85])                                           // step length
        val ser = RunSeries.build(log)
        assertEquals(249.0, ser.metric("gct")!!.avg[10], 1e-9); assertEquals(247.0, ser.metric("gct")!!.l[10], 1e-9); assertEquals(251.0, ser.metric("gct")!!.r[10], 1e-9)
        assertEquals(6.0, ser.metric("vr")!!.mean()!!, 1e-9); assertEquals(9.625, ser.metric("lss")!!.mean()!!, 1e-9)
        assertEquals(249, ser.splits(20.0)[0].gct)
        val msgs = FitDecoder.decode(fit)
        assertEquals(1, msgs.count { it.global == 207 }); assertEquals(6, msgs.count { it.global == 206 })
    }
}

class RunDeleteTests {
    private fun mk(): File = java.nio.file.Files.createTempDirectory("del").toFile()
    @Test fun deletesOnlyThatRunAndItsBookkeeping() {
        val d = mk()
        for (n in listOf("a.fit", "a.raw.jsonl", "b.fit", "b.raw.jsonl")) File(d, n).writeText("x$n")
        val st = SyncState(File(d, "sync-state.json")); st.confirm("a.fit", File(d, "a.fit").length(), "h", 1L); st.confirm("b.fit", File(d, "b.fit").length(), "h", 1L)
        File(d, "runs-index.json").writeText(Json.value(mapOf("runs" to mapOf("a.fit" to mapOf("start" to 1L), "b.fit" to mapOf("start" to 2L)))))
        val r = RunDelete.delete(d, "a.fit")
        assertTrue(r.wasSynced)
        assertFalse(File(d, "a.fit").exists()); assertFalse(File(d, "a.raw.jsonl").exists())
        assertTrue(File(d, "b.fit").exists()); assertTrue(File(d, "b.raw.jsonl").exists())
        assertNull(SyncState(File(d, "sync-state.json")).get("a.fit")); assertNotNull(SyncState(File(d, "sync-state.json")).get("b.fit"))
        val idx = Json.parseObject(File(d, "runs-index.json").readText())!!["runs"] as Map<*, *>
        assertFalse(idx.containsKey("a.fit")); assertTrue(idx.containsKey("b.fit"))
    }
    @Test fun unsyncedIsReportedAndBadNamesRefused() {
        val d = mk(); File(d, "c.fit").writeText("c")
        assertFalse(RunDelete.delete(d, "c.fit").wasSynced)
        for (bad in listOf("../c.fit", "x/c.fit", ".c.fit", "c.txt", "sync-state.json")) assertThrows(IllegalArgumentException::class.java) { RunDelete.delete(d, bad) }
        File(d, "sync-state.json").writeText("{}"); assertTrue(File(d, "sync-state.json").exists())
    }
}

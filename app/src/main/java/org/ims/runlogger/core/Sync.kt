package org.ims.runlogger.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

object Hash {
    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { ins -> val b = ByteArray(64 * 1024); while (true) { val n = ins.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return LogLines.hex(md.digest())
    }
}

/** sync-state.json: which files the server has confirmed. Written atomically (temp file, then rename). */
class SyncState(private val file: File) {
    data class Entry(val name: String, val size: Long, val sha256: String, val confirmedAt: Long)
    private val entries = LinkedHashMap<String, Entry>()

    init {
        if (file.exists()) {
            val m = try { Json.parseObject(file.readText()) } catch (_: Exception) { null }
            (m?.get("files") as? List<*>)?.forEach { o ->
                @Suppress("UNCHECKED_CAST") val e = o as? Map<String, Any?> ?: return@forEach
                val n = e.str("name"); val sz = e.lng("size"); val h = e.str("sha256"); val c = e.lng("confirmedAt")
                if (n != null && sz != null && h != null && c != null) entries[n] = Entry(n, sz, h, c)
            }
        }
    }

    fun get(name: String) = entries[name]
    fun all(): List<Entry> = entries.values.toList()
    fun isConfirmed(f: File): Boolean { val e = entries[f.name] ?: return false; return e.size == f.length() }
    fun confirm(name: String, size: Long, sha: String, now: Long) { entries[name] = Entry(name, size, sha, now); save() }
    fun remove(name: String) { entries.remove(name); save() }

    fun save() {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(Json.value(mapOf("files" to entries.values.map { mapOf("name" to it.name, "size" to it.size, "sha256" to it.sha256, "confirmedAt" to it.confirmedAt) })))
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}

/** What the engine needs from the network. The Android implementation uses HttpURLConnection; tests use a fake. */
interface Transport {
    /** HTTP status of GET /__fs/ping (sends the stored cookie). Throws IOException if the server cannot be reached. */
    fun ping(): Int
    /** POST /__login. Returns the HTTP status (303 = success; the cookie is stored inside the transport). */
    fun login(pin: String): Int
    /** PUT /__inbox/runs/<name>. Returns status and whether the server said duplicate. */
    fun put(name: String, file: File, sha256: String): Pair<Int, Boolean>
}

class SyncReport(val uploaded: List<String>, val duplicates: List<String>, val failed: List<String>, val deleted: List<String>, val outcome: Outcome) {
    enum class Outcome { DONE, NOT_AT_HOME, PIN_REJECTED, NETWORK_LOST }
    val message: String get() = when (outcome) {
        Outcome.PIN_REJECTED -> "Check the IMS PIN in Settings"
        Outcome.NOT_AT_HOME -> "Not at home"
        Outcome.NETWORK_LOST -> "Connection lost, will try again"
        Outcome.DONE -> if (failed.isEmpty()) "Synced ${uploaded.size + duplicates.size} file(s)" else "${failed.size} file(s) not sent yet"
    }
}

class SyncEngine(private val t: Transport, private val state: SyncState, private val pin: String, private val keepDays: Int, private val now: () -> Long) {
    private var loginTried = false

    private class Stop(val outcome: SyncReport.Outcome) : Exception()

    private fun ensureLogin() {
        if (loginTried) throw Stop(SyncReport.Outcome.PIN_REJECTED)
        loginTried = true
        val s = try { t.login(pin) } catch (e: IOException) { throw Stop(SyncReport.Outcome.NETWORK_LOST) }
        if (s != 303 && s != 200) throw Stop(SyncReport.Outcome.PIN_REJECTED)   // wrong PIN: stop at once, never hammer the server
        loginTried = false
    }

    /** [skip] = files that must not be touched (the run being recorded right now). */
    fun run(runsDir: File, skip: Set<String> = emptySet()): SyncReport {
        val up = ArrayList<String>(); val dup = ArrayList<String>(); val failed = ArrayList<String>(); val deleted = ArrayList<String>()
        try {
            val p = try { t.ping() } catch (e: IOException) { return SyncReport(up, dup, failed, deleted, SyncReport.Outcome.NOT_AT_HOME) }
            if (p == 401) { ensureLogin() } else if (p != 200) return SyncReport(up, dup, failed, deleted, SyncReport.Outcome.NOT_AT_HOME)

            val files = (runsDir.listFiles() ?: emptyArray()).filter { (it.name.endsWith(".fit") || it.name.endsWith(".raw.jsonl")) && it.name !in skip }
                .sortedWith(compareBy({ it.name.substringBefore('.') }, { if (it.name.endsWith(".fit")) 0 else 1 }))
            for (f in files) {
                if (state.isConfirmed(f)) continue
                val sha = Hash.sha256(f)
                var res = try { t.put(f.name, f, sha) } catch (e: IOException) { throw Stop(SyncReport.Outcome.NETWORK_LOST) }
                if (res.first == 401) {
                    ensureLogin()
                    res = try { t.put(f.name, f, sha) } catch (e: IOException) { throw Stop(SyncReport.Outcome.NETWORK_LOST) }
                }
                when {
                    res.first == 204 -> { state.confirm(f.name, f.length(), sha, now()); up.add(f.name) }
                    res.first == 200 && res.second -> { state.confirm(f.name, f.length(), sha, now()); dup.add(f.name) }
                    res.first == 401 -> throw Stop(SyncReport.Outcome.PIN_REJECTED)
                    else -> failed.add(f.name)    // e.g. 413/500: leave unconfirmed, keep the file, try next time
                }
            }
            val cutoff = now() - keepDays * 86_400_000L
            for (e in state.all()) {
                val f = File(runsDir, e.name)
                if (f.exists() && e.confirmedAt <= cutoff && f.length() == e.size && f.name !in skip) { if (f.delete()) { deleted.add(e.name); state.remove(e.name) } }
                else if (!f.exists()) state.remove(e.name)
            }
        } catch (s: Stop) {
            return SyncReport(up, dup, failed, deleted, s.outcome)
        }
        return SyncReport(up, dup, failed, deleted, SyncReport.Outcome.DONE)
    }
}

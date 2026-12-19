package org.ims.runlogger

import org.ims.runlogger.core.Transport
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Talks plain HTTP to the IMS server on the home network, and to nothing else. */
class HttpTransport(private val settings: Settings) : Transport {
    private fun base(): String {
        val s = settings.server.removePrefix("http://").trimEnd('/')
        return "http://$s"
    }
    private fun open(path: String, method: String, connectMs: Int = 3000, readMs: Int = 3000): HttpURLConnection {
        val c = URL(base() + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = connectMs; c.readTimeout = readMs
        c.instanceFollowRedirects = false
        c.useCaches = false
        settings.cookie?.let { c.setRequestProperty("Cookie", it) }
        return c
    }

    override fun ping(): Int {
        val c = open("/__fs/ping", "GET")
        try { return c.responseCode } finally { c.disconnect() }
    }

    override fun login(pin: String): Int {
        val c = open("/__login", "POST")
        try {
            val body = ("pin=" + URLEncoder.encode(pin, "UTF-8") + "&next=%2F").toByteArray()
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            val code = c.responseCode
            if (code == 303 || code == 200) {
                val cookies = c.headerFields.entries.firstOrNull { it.key.equals("Set-Cookie", true) }?.value.orEmpty()
                val auth = cookies.map { it.substringBefore(';') }.firstOrNull { it.startsWith("ims_auth=") }
                if (auth != null) settings.cookie = auth
            }
            return code
        } finally { c.disconnect() }
    }

    override fun put(name: String, file: File, sha256: String): Pair<Int, Boolean> {
        val c = open("/__inbox/runs/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20"), "PUT", 5000, 60000)
        try {
            c.doOutput = true
            c.setRequestProperty("X-IMS", "1")
            c.setRequestProperty("X-IMS-Sha256", sha256)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(file.length())      // streams from disk; never loads the file into memory
            c.outputStream.use { out -> FileInputStream(file).use { it.copyTo(out, 64 * 1024) } }
            val code = c.responseCode
            var dup = false
            if (code == 200) {
                val text = try { c.inputStream.bufferedReader().readText() } catch (_: IOException) { "" }
                dup = text.contains("\"duplicate\"") && text.contains("true")
            }
            return code to dup
        } finally { c.disconnect() }
    }
}

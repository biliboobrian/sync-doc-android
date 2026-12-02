package app.syncdoc.android

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** A file or folder on the server. [mtime] is in Unix milliseconds. */
data class Entry(
    val path: String,
    val dir: Boolean,
    val size: Long,
    val mtime: Long,
    val hash: String,
    val deleted: Boolean,
    val seq: Long,
) {
    companion object {
        fun from(o: JSONObject) = Entry(
            o.getString("path"), o.optBoolean("dir"), o.optLong("size"), o.optLong("mtime"),
            o.optString("hash"), o.optBoolean("deleted"), o.optLong("seq"),
        )
    }
}

/**
 * A page of the change feed. [reset]: [changes] is a full snapshot of what the
 * user can see (rights changed; or server restored from a backup if [restore]).
 * [perms] is null with servers older than 0.2 (no rights).
 */
class Changes(
    val cursor: Long, val more: Boolean, val reset: Boolean, val restore: Boolean,
    val changes: List<Entry>, val perms: Perms?,
)

open class ApiException(val code: Int, message: String, val current: Entry? = null) : IOException(message)
class UnauthorizedException : ApiException(401, "Session expirée, reconnectez-vous")

/** Minimal client for the SyncDoc REST API, on top of HttpURLConnection (no dependency). */
class Api(base: String, private val token: String?) {
    val base = base.trimEnd('/')

    private fun open(method: String, path: String): HttpURLConnection {
        val c = URL(base + path).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15_000
        c.readTimeout = 120_000
        c.useCaches = false
        token?.let { c.setRequestProperty("Authorization", "Bearer $it") }
        c.setRequestProperty("User-Agent", "SyncDoc-Android/${BuildConfig.VERSION_NAME}")
        return c
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code < 300) return
        val body = runCatching { c.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull().orEmpty()
        val j = runCatching { JSONObject(body) }.getOrNull()
        if (code == 401) throw UnauthorizedException()
        val current = j?.optJSONObject("current")?.let { Entry.from(it) }
        val msg = j?.optString("error")?.takeIf { it.isNotEmpty() } ?: "erreur HTTP $code"
        throw ApiException(code, msg, current)
    }

    private fun json(method: String, path: String, body: JSONObject? = null): JSONObject {
        val c = open(method, path)
        try {
            if (body != null) {
                val bytes = body.toString().toByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            check(c)
            val text = c.inputStream.bufferedReader().use { it.readText() }
            return if (text.isBlank() || text.trimStart().startsWith("[")) JSONObject() else JSONObject(text)
        } finally {
            c.disconnect()
        }
    }

    fun login(user: String, password: String, device: String): String {
        try {
            return json("POST", "/api/login", JSONObject().put("username", user).put("password", password).put("device", device))
                .getString("token")
        } catch (e: UnauthorizedException) {
            throw ApiException(401, "Identifiant ou mot de passe incorrect")
        }
    }

    fun logout() { json("POST", "/api/logout") }

    fun me(): JSONObject = json("GET", "/api/me")

    fun changes(since: Long, wait: Int = 0): Changes {
        val j = json("GET", "/api/changes?since=$since&wait=$wait")
        val arr = j.optJSONArray("changes")
        val list = ArrayList<Entry>(arr?.length() ?: 0)
        if (arr != null) for (i in 0 until arr.length()) list.add(Entry.from(arr.getJSONObject(i)))
        return Changes(j.optLong("cursor"), j.optBoolean("more"), j.optBoolean("reset"), j.optBoolean("restore"), list, Perms.from(j))
    }

    /** Streams the file into [out] and returns the SHA-256 of the received bytes. */
    fun download(path: String, out: OutputStream): String {
        val c = open("GET", "/api/files/" + escapePath(path))
        try {
            check(c)
            val md = MessageDigest.getInstance("SHA-256")
            c.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
            return hex(md.digest())
        } finally {
            c.disconnect()
        }
    }

    /** [base]: null = overwrite, "" = must not exist, otherwise expected server hash. */
    fun upload(path: String, file: File, mtime: Long, hash: String, base: String?): Entry {
        var q = "?mtime=$mtime"
        if (base != null) q += "&base=" + URLEncoder.encode(base, "UTF-8")
        val c = open("PUT", "/api/files/" + escapePath(path) + q)
        try {
            c.doOutput = true
            c.setFixedLengthStreamingMode(file.length())
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setRequestProperty("X-Content-Hash", hash)
            file.inputStream().use { input -> c.outputStream.use { input.copyTo(it, 64 * 1024) } }
            check(c)
            return Entry.from(JSONObject(c.inputStream.bufferedReader().use { it.readText() }))
        } finally {
            c.disconnect()
        }
    }

    fun mkdir(path: String) { json("POST", "/api/mkdir", JSONObject().put("path", path)) }

    fun delete(path: String, base: String?) {
        val q = if (base != null) "?base=" + URLEncoder.encode(base, "UTF-8") else ""
        json("DELETE", "/api/files/" + escapePath(path) + q)
    }

    /** Creates a public link for a file and returns its URL. */
    fun share(path: String): String = json("POST", "/api/shares", JSONObject().put("path", path)).getString("url")

    companion object {
        fun escapePath(p: String) = p.split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }

        fun hex(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) sb.append(String.format("%02x", x))
            return sb.toString()
        }

        fun hashFile(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return hex(md.digest())
        }
    }
}

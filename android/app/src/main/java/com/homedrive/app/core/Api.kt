package com.homedrive.app.core

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

/** HomeDrive answered, with an error. */
class ApiException(val status: Int, message: String) : IOException(message) {
    /** This phone isn't paired with the HomeDrive (or was removed from it). */
    val needsPairing: Boolean get() = status == 403 && (message ?: "").contains("paired", ignoreCase = true)

    /** The sign-in ran out or the password changed. */
    val signedOut: Boolean get() = status == 401
}

data class Entry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val size: Long,
    val modified: Double,
    val mime: String?,
    val starred: Boolean,
) {
    companion object {
        fun from(m: Map<String, Any?>) = Entry(
            name = m.str("name") ?: "",
            path = m.str("path") ?: "",
            isDir = m.bool("is_dir"),
            size = m.long("size"),
            modified = m.double("modified"),
            mime = m.str("mime"),
            starred = m.bool("starred"),
        )
    }
}

data class SignIn(val token: String, val deviceKey: String, val deviceId: String, val username: String, val isAdmin: Boolean)

data class Health(val version: String, val pairing: Boolean, val sync: Boolean)

data class Me(
    val username: String,
    val isAdmin: Boolean,
    val used: Long,
    val total: Long,
    val free: Long,
    val quota: Boolean, // total is this account's limit (else: the whole disk)
    val address: String?,
    val linksEnabled: Boolean,
    val driveUsed: Long, // this account's files
    val cleanupDays: Int, // the trash is emptied after this many days (0 = never)
)

/** Something in HomeDrive's Trash. */
data class TrashItem(val trashName: String, val original: String, val deleted: Double, val entry: Entry)

data class Share(val url: String?, val hasPassword: Boolean)

data class PairCode(val code: String, val expires: Long)

data class Saved(val path: String, val size: Long, val modified: Double, val sha256: String?)

data class Device(val id: String, val name: String, val thisDevice: Boolean, val lastSeen: Double)

/**
 * Talks to a HomeDrive server like the other apps do: a sign-in token plus this
 * phone's device key on every request.
 */
class Api(base: String, @Volatile var token: String = "", @Volatile var deviceKey: String = "") {
    val base: String = base.trimEnd('/')
    var connectTimeoutMs = 15_000
    var readTimeoutMs = 60_000

    companion object {
        const val DEVICE_HEADER = "X-HomeDrive-Device"
    }

    private fun url(path: String, query: List<Pair<String, String>>): URL {
        val sb = StringBuilder(base).append(path)
        if (query.isNotEmpty()) {
            sb.append('?')
            query.forEachIndexed { i, (k, v) ->
                if (i > 0) sb.append('&')
                sb.append(enc(k)).append('=').append(enc(v))
            }
        }
        return java.net.URI(sb.toString()).toURL()
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun connect(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        readTimeout: Int = readTimeoutMs,
    ): HttpURLConnection {
        val c = url(path, query).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeout
        c.instanceFollowRedirects = false
        c.useCaches = false
        c.setRequestProperty("Accept", "application/json")
        c.setRequestProperty("User-Agent", "HomeDrive-Android")
        if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
        if (deviceKey.isNotEmpty()) c.setRequestProperty(DEVICE_HEADER, deviceKey)
        return c
    }

    /** Throws ApiException for error answers; returns the connection otherwise. */
    private fun check(c: HttpURLConnection): HttpURLConnection {
        val code = c.responseCode
        if (code >= 400 || code in 300..399) {
            val text = try {
                (c.errorStream ?: c.inputStream)?.use { it.readBytes().decodeToString() } ?: ""
            } catch (e: IOException) {
                ""
            }
            c.disconnect()
            val detail = try {
                Json.asObj(Json.parse(text))?.str("detail")
            } catch (e: JsonException) {
                null
            }
            throw ApiException(code, detail ?: if (code == 404) "That address doesn't look like a HomeDrive." else "HomeDrive answered $code")
        }
        return c
    }

    private fun call(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: Map<String, Any?>? = null,
    ): Map<String, Any?> {
        val c = connect(method, path, query)
        try {
            if (body != null) {
                val bytes = Json.write(body).encodeToByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                // Small, so it's sent in one piece (not streamed): then a refusal (401) still comes with its message.
                c.outputStream.use { it.write(bytes) }
            }
            check(c)
            if (c.responseCode == HttpURLConnection.HTTP_NO_CONTENT) return emptyMap()
            val text = c.inputStream.use { it.readBytes().decodeToString() }
            if (text.isBlank()) return emptyMap()
            return Json.asObj(Json.parse(text)) ?: emptyMap()
        } catch (e: JsonException) {
            throw IOException("HomeDrive's answer was cut off", e)
        } finally {
            c.disconnect()
        }
    }

    fun health(): Health {
        val m = call("GET", "/api/health")
        if (m.str("name") != "HomeDrive") throw ApiException(404, "That address doesn't look like a HomeDrive.")
        return Health(m.str("version") ?: "", m.bool("pairing"), m.bool("sync"))
    }

    fun login(username: String, password: String): SignIn {
        val m = call("POST", "/api/login", body = mapOf("username" to username, "password" to password))
        // A plain sign-in: no new device key (this phone keeps the one it has).
        return SignIn(m.str("token") ?: "", "", "", m.str("username") ?: username, m.bool("is_admin"))
    }

    fun pair(code: String, username: String, password: String, deviceName: String): SignIn {
        val m = call(
            "POST", "/api/pair",
            body = mapOf("code" to code, "username" to username, "password" to password, "device_name" to deviceName),
        )
        return SignIn(
            m.str("token") ?: "", m.str("device_key") ?: "", m.str("device_id") ?: "",
            m.str("username") ?: username, m.bool("is_admin"),
        )
    }

    /** A fresh sign-in, so a phone in use is never signed out after 30 days. */
    fun refreshToken(): String = call("POST", "/api/token/refresh").str("token")
        ?: throw IOException("No sign-in in HomeDrive's answer")

    fun me(): Me {
        val m = call("GET", "/api/me")
        return Me(
            m.str("username") ?: "", m.bool("is_admin"), m.long("used"), m.long("total"), m.long("free"),
            m.str("scope") == "quota", m.str("address"), m.bool("links_enabled"),
            m.long("drive_used"), m.long("cleanup_days").toInt(),
        )
    }

    fun list(path: String): List<Entry> = call("GET", "/api/list", listOf("path" to path)).objs("entries").map(Entry::from)

    fun recent(): List<Entry> = call("GET", "/api/recent", listOf("limit" to "100")).objs("entries").map(Entry::from)

    fun starred(): List<Entry> = call("GET", "/api/starred").objs("entries").map(Entry::from)

    fun search(query: String): List<Entry> = call("GET", "/api/search", listOf("q" to query)).objs("entries").map(Entry::from)

    fun mkdir(path: String): Entry = Entry.from(call("POST", "/api/mkdir", body = mapOf("path" to path)))

    /** Makes a folder (and the ones it's in); fine if it's already there. */
    fun ensureFolder(path: String) {
        if (path.isEmpty()) return
        try {
            mkdir(path)
        } catch (e: ApiException) {
            if (e.status != 409) throw e
        }
    }

    fun move(src: String, dst: String): Entry = Entry.from(call("POST", "/api/move", body = mapOf("src" to src, "dst" to dst)))

    /** Moves something to HomeDrive's Trash. */
    fun delete(path: String) {
        call("POST", "/api/delete", body = mapOf("path" to path))
    }

    fun trash(): List<TrashItem> = call("GET", "/api/trash").objs("entries").map {
        TrashItem(it.str("trash_name") ?: "", it.str("original") ?: "", it.double("deleted"), Entry.from(it))
    }

    /** Puts something back from the Trash to where it was. */
    fun restore(trashName: String): Entry = Entry.from(call("POST", "/api/trash/restore", body = mapOf("name" to trashName)))

    fun star(path: String, on: Boolean) {
        call("POST", "/api/star", body = mapOf("path" to path, "starred" to on))
    }

    fun createShare(path: String, expiresDays: Int?, password: String?): Share {
        val body = mutableMapOf<String, Any?>("path" to path)
        if (expiresDays != null) body["expires_days"] = expiresDays
        if (!password.isNullOrEmpty()) body["password"] = password
        val m = call("POST", "/api/shares", body = body)
        return Share(m.str("url")?.takeIf { it.isNotEmpty() }, m.bool("has_password"))
    }

    fun newPairCode(): PairCode {
        val m = call("POST", "/api/devices/code", body = emptyMap())
        return PairCode(m.str("code") ?: "", m.long("expires"))
    }

    fun devices(): List<Device> = call("GET", "/api/devices").objs("devices").map {
        Device(it.str("id") ?: "", it.str("name") ?: "", it.bool("this_device"), it.double("last_seen"))
    }

    fun removeDevice(id: String) {
        call("DELETE", "/api/devices/" + enc(id))
    }

    /** Streams a file to out. Returns the number of bytes. */
    fun download(path: String, out: OutputStream, progress: (Long) -> Unit = {}): Long {
        val c = connect("GET", "/api/download", listOf("path" to path), readTimeout = 120_000)
        c.setRequestProperty("Accept", "*/*")
        c.setRequestProperty("Accept-Encoding", "identity")
        try {
            check(c)
            val expected = c.contentLengthLong
            var total = 0L
            c.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    progress(total)
                }
            }
            if (expected >= 0 && total != expected) throw IOException("The download was cut off")
            return total
        } finally {
            c.disconnect()
        }
    }

    /** A small JPEG preview, or null if this kind of file has none. */
    fun thumbnail(path: String, size: Int): ByteArray? {
        val c = connect("GET", "/api/thumbnail", listOf("path" to path, "size" to size.toString()))
        c.setRequestProperty("Accept", "image/jpeg")
        try {
            val code = c.responseCode
            if (code == 404 || code == 415) return null
            check(c)
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    /**
     * Uploads one file into folder. If the name is taken, HomeDrive saves it as
     * "name (1).ext" (see Saved.path). Checks HomeDrive got exactly these bytes.
     */
    fun upload(
        folder: String,
        name: String,
        size: Long,
        input: InputStream,
        progress: (Long) -> Unit = {},
    ): Saved {
        val boundary = "homedrive" + randomHex(12)
        val safeName = name.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "")
        val head = ("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"$safeName\"\r\n" +
            "Content-Type: application/octet-stream\r\n\r\n").encodeToByteArray()
        val tail = "\r\n--$boundary--\r\n".encodeToByteArray()
        val c = connect("POST", "/api/upload", listOf("path" to folder), readTimeout = 300_000)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            c.setFixedLengthStreamingMode(head.size + size + tail.size)
            c.outputStream.use { out ->
                out.write(head)
                val buf = ByteArray(64 * 1024)
                var sent = 0L
                while (sent < size) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), size - sent).toInt())
                    if (n < 0) throw IOException("The file got shorter while it was being uploaded")
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    sent += n
                    progress(sent)
                }
                out.write(tail)
            }
            check(c)
            val text = c.inputStream.use { it.readBytes().decodeToString() }
            val saved = Json.obj(text).objs("saved").firstOrNull() ?: throw IOException("HomeDrive didn't confirm the upload")
            val result = Saved(saved.str("path") ?: "", saved.long("size"), saved.double("modified"), saved.str("sha256"))
            val sent = digest.digest().joinToString("") { "%02x".format(it) }
            if (result.sha256 != null && result.sha256 != sent) throw IOException("The upload arrived damaged. It will be tried again.")
            return result
        } catch (e: JsonException) {
            throw IOException("HomeDrive's answer was cut off", e)
        } finally {
            c.disconnect()
        }
    }

    private fun randomHex(n: Int): String {
        val b = ByteArray(n)
        java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}

/** A message for people, for any error talking to HomeDrive. */
fun friendlyError(e: Throwable): String = when {
    e is ApiException && e.needsPairing -> "This phone was removed from your HomeDrive. Sign in again with a new pairing code."
    e is ApiException && e.signedOut -> "Your sign-in ran out. Sign in again."
    e is ApiException -> e.message ?: "HomeDrive said no."
    e is java.net.UnknownHostException || e is java.net.ConnectException || e is java.net.SocketTimeoutException ||
        e is java.net.NoRouteToHostException ->
        "Can't reach your HomeDrive. Check your internet connection, and that the HomeDrive computer is on."
    e is javax.net.ssl.SSLException -> "Couldn't connect securely to your HomeDrive."
    else -> e.message ?: "Something went wrong."
}

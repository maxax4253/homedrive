package com.homedrive.app.core

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI

/** Is there a newer version of this app? (It's installed from GitHub, not a store.) */
object Updates {
    data class Available(val version: String, val url: String)

    private const val RELEASES = "https://api.github.com/repos/maxax4253/homedrive/releases?per_page=100"

    fun check(current: String): Available? {
        val c = URI(RELEASES).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}")
            val list = Json.parse(c.inputStream.use { it.readBytes().decodeToString() }) as? List<*> ?: return null
            var best: Available? = null
            for (r in list) {
                val m = Json.asObj(r) ?: continue
                val tag = m.str("tag_name") ?: continue
                if (!tag.startsWith("android-v") || m["draft"] == true || m["prerelease"] == true) continue
                val version = tag.removePrefix("android-v")
                val apk = (m["assets"] as? List<*>)?.mapNotNull { Json.asObj(it) }
                    ?.firstOrNull { it.str("name") == "HomeDrive.apk" }?.str("browser_download_url") ?: continue
                if (newer(version, best?.version ?: current)) best = Available(version, apk)
            }
            return best
        } finally {
            c.disconnect()
        }
    }

    /** "1.2.10" is newer than "1.2.9", and "1.0.0" than "1.0.0-beta.2" (which is newer than "1.0.0-beta.1"). */
    fun newer(a: String, b: String): Boolean {
        val (aCore, aPre) = parse(a)
        val (bCore, bPre) = parse(b)
        for (i in 0 until 3) if (aCore[i] != bCore[i]) return aCore[i] > bCore[i]
        return when {
            aPre == null -> bPre != null
            bPre == null -> false
            else -> comparePre(aPre, bPre) > 0
        }
    }

    private fun parse(v: String): Pair<List<Long>, String?> {
        val core = v.substringBefore('-')
        val pre = if (v.contains('-')) v.substringAfter('-') else null
        val nums = core.split('.').map { it.toLongOrNull() ?: 0 }
        return List(3) { nums.getOrElse(it) { 0 } } to pre
    }

    private fun comparePre(a: String, b: String): Int {
        val x = a.split('.')
        val y = b.split('.')
        for (i in 0 until maxOf(x.size, y.size)) {
            if (i >= x.size) return -1
            if (i >= y.size) return 1
            val xn = x[i].toLongOrNull()
            val yn = y[i].toLongOrNull()
            val c = when {
                xn != null && yn != null -> xn.compareTo(yn)
                xn != null -> -1 // numbers come before words
                yn != null -> 1
                else -> x[i].compareTo(y[i])
            }
            if (c != 0) return c
        }
        return 0
    }
}

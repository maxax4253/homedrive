package com.homedrive.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.core.content.FileProvider
import com.homedrive.app.core.Api
import com.homedrive.app.core.Entry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Opening files from HomeDrive in other apps, and saving them to the phone. */
object OpenFiles {
    private fun key(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Downloads a file into the app's cache (reusing an earlier copy if the file
     * hasn't changed) so another app can open it.
     */
    fun download(context: Context, api: Api, e: Entry, progress: (Float) -> Unit): File {
        val dir = File(context.cacheDir, "open/" + key(e.path))
        dir.mkdirs()
        val name = e.name.replace('/', '_').ifBlank { "file" }
        val file = File(dir, name)
        val marker = File(dir, ".version")
        val want = "${e.modified}:${e.size}"
        if (file.exists() && file.length() == e.size && marker.exists() && marker.readText() == want) return file
        val tmp = File(dir, ".download")
        tmp.outputStream().use { out ->
            api.download(e.path, out) { n -> progress(if (e.size > 0) n.toFloat() / e.size else 0f) }
        }
        file.delete()
        if (!tmp.renameTo(file)) throw IOException("Couldn't save the file on this phone")
        marker.writeText(want)
        return file
    }

    fun viewIntent(context: Context, file: File, mime: String?): Intent {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        return Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime?.takeIf { it.isNotBlank() } ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Saves a file to wherever you picked on the phone. */
    fun saveTo(context: Context, api: Api, e: Entry, target: Uri, progress: (Float) -> Unit) {
        val out = context.contentResolver.openOutputStream(target, "w") ?: throw IOException("Couldn't write there")
        out.use { api.download(e.path, it) { n -> progress(if (e.size > 0) n.toFloat() / e.size else 0f) } }
    }

    /**
     * Opened copies are kept for a day. Copies waiting for an upload are deleted
     * when it's over; any left after two weeks belonged to an upload that's gone.
     */
    fun cleanOld(context: Context) {
        val now = System.currentTimeMillis()
        val day = 24 * 3600_000L
        for ((base, keep) in listOf(File(context.cacheDir, "open") to day, Uploads.copiesDir(context) to 14 * day)) {
            base.listFiles()?.forEach { d -> if (d.lastModified() < now - keep) d.deleteRecursively() }
        }
    }
}

/** Small previews of photos, kept in memory and in the app's cache. */
object Thumbs {
    private val memory = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024 / 16).toInt()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val loading = Semaphore(4)

    private val none = java.util.Collections.synchronizedSet(HashSet<String>())

    /** The kinds of pictures HomeDrive makes previews of. */
    fun canHave(e: Entry): Boolean {
        if (e.isDir) return false
        val n = e.name.lowercase()
        return n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".gif")
    }

    fun cached(e: Entry, size: Int): Bitmap? = memory.get(cacheKey(e, size))

    private fun cacheKey(e: Entry, size: Int) = "${e.path}@${e.modified}@$size"

    suspend fun load(context: Context, api: Api, e: Entry, size: Int): Bitmap? {
        val key = cacheKey(e, size)
        memory.get(key)?.let { return it }
        if (key in none) return null
        return withContext(Dispatchers.IO) {
            loading.withPermit {
                memory.get(key) ?: try {
                    val name = MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
                    val file = File(context.cacheDir, "thumbs/$name.jpg")
                    val bytes = if (file.exists()) {
                        file.readBytes()
                    } else {
                        api.thumbnail(e.path, size)?.also {
                            file.parentFile?.mkdirs()
                            file.writeBytes(it)
                        }
                    }
                    val bitmap = bytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    if (bitmap == null) none.add(key) else memory.put(key, bitmap)
                    bitmap
                } catch (ex: IOException) {
                    null
                }
            }
        }
    }
}

package com.homedrive.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.storage.StorageManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.IntentCompat
import com.homedrive.app.ui.HomeDriveTheme
import com.homedrive.app.ui.ShareScreen
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** "Share → HomeDrive" from any app: pick a folder, and it uploads in the background. */
class ShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val shared = Shared.from(this, intent)
        setContent {
            HomeDriveTheme {
                ShareScreen(
                    shared = shared,
                    onOpenApp = {
                        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        finish()
                    },
                    onDone = { count ->
                        if (count > 0) {
                            val what = if (count == 1) "1 file" else "$count files"
                            Toast.makeText(this, "Uploading $what to HomeDrive", Toast.LENGTH_SHORT).show()
                        }
                        finish()
                    },
                )
            }
        }
    }
}

/** What another app shared with HomeDrive: files, or some text. */
data class Shared(val uris: List<Uri>, val text: String?) {
    val count: Int get() = uris.size + if (text != null) 1 else 0

    companion object {
        fun from(context: Context, intent: Intent?): Shared {
            if (intent == null) return Shared(emptyList(), null)
            val found = LinkedHashSet<Uri>()
            when (intent.action) {
                Intent.ACTION_SEND ->
                    IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { found.add(it) }
                Intent.ACTION_SEND_MULTIPLE ->
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { found.addAll(it) }
            }
            if (found.isEmpty()) {
                // Some apps only put what they share in the clip.
                intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { found.add(it) } }
            }
            val ours = context.packageName + ".files"
            // Only files other apps hand over (never a path into this app's own storage).
            val uris = found.filter { it.scheme == "content" && it.authority != ours }
            val text = if (uris.isEmpty()) intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() } else null
            return Shared(uris, text)
        }
    }

    /**
     * Copies everything into the app's own space (access to what was shared ends
     * when this screen closes), then starts the uploads.
     */
    fun saveTo(context: Context, folder: String, progress: (Int) -> Unit): Int {
        val items = uris.map { Uploads.describe(context, it) }.toMutableList()
        val need = items.sumOf { it.size.coerceAtLeast(0) }
        if (need > 0 && need > freeSpace(context) - 200_000_000L) {
            throw IOException("There isn't enough free space on this phone to prepare the upload.")
        }
        val ready = ArrayList<Uploads.Item>()
        for ((i, item) in items.withIndex()) {
            progress(i)
            ready.add(Uploads.copyForUpload(context, item))
        }
        if (text != null) {
            val dir = File(Uploads.copiesDir(context), UUID.randomUUID().toString())
            dir.mkdirs()
            val name = "Note " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH.mm")) + ".txt"
            val f = File(dir, name)
            f.writeText(text)
            ready.add(Uploads.Item(Uri.fromFile(f), name, f.length()))
        }
        for (r in ready) Uploads.enqueue(context, r, folder)
        return ready.size
    }

    /** Space for the copies (counting what Android would clear from other apps' caches to make room). */
    private fun freeSpace(context: Context): Long {
        val storage = context.getSystemService(StorageManager::class.java) ?: return context.cacheDir.usableSpace
        return try {
            storage.getAllocatableBytes(storage.getUuidForPath(context.cacheDir))
        } catch (e: IOException) {
            context.cacheDir.usableSpace
        }
    }
}

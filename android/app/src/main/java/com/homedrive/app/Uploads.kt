package com.homedrive.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.cleanFileName
import com.homedrive.app.core.friendlyError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Uploads run as background work, so they finish even if you leave the app,
 * and are tried again when the connection comes back.
 */
object Uploads {
    const val TAG = "upload"

    /** A file chosen in the app, or shared to HomeDrive from another app. */
    data class Item(val uri: Uri, val name: String, val size: Long)

    /** Name and size of a picked or shared file (size -1 if the app that has it won't say). */
    fun describe(context: Context, uri: Uri): Item {
        var name: String? = null
        var size = -1L
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        } catch (e: Exception) {
            // Some apps share things that can't be described: fall back below.
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Shared file"
        return Item(uri, cleanName(name ?: fallback), size)
    }

    fun cleanName(name: String): String = cleanFileName(name, "Shared file")

    /**
     * Keeps permission to read a file chosen in the system picker, so the upload
     * can read it later. Returns false if that's not possible (then it has to
     * be copied first).
     */
    fun keepAccess(context: Context, uri: Uri): Boolean = try {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    } catch (e: SecurityException) {
        false
    }

    /**
     * Where copies wait for their upload: the app's own storage, which (unlike
     * its cache) Android never clears, so an upload waiting for a connection
     * still has its file days later. Each copy is deleted when its upload is over.
     */
    fun copiesDir(context: Context): File = File(context.noBackupFilesDir, "pending-uploads")

    /** Copies something shared to us into the app's own space (access to it ends when the share screen closes). */
    fun copyForUpload(context: Context, item: Item): Item {
        val dir = File(copiesDir(context), UUID.randomUUID().toString())
        dir.mkdirs()
        val f = File(dir, item.name)
        val input = context.contentResolver.openInputStream(item.uri) ?: throw IOException("Couldn't read “${item.name}”")
        input.use { inp -> f.outputStream().use { inp.copyTo(it, 64 * 1024) } }
        return Item(Uri.fromFile(f), item.name, f.length())
    }

    /** An upload is over (done, or given up): let go of the file. */
    fun finished(context: Context, uri: Uri) {
        if (uri.scheme == "content") {
            try {
                context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: SecurityException) {
                // It wasn't kept (or is already let go).
            }
        } else {
            deleteCopy(context, uri)
        }
    }

    /** Deletes a copy made by copyForUpload (and nothing else). */
    fun deleteCopy(context: Context, uri: Uri) {
        if (uri.scheme != "file") return
        val dir = File(uri.path ?: return).parentFile ?: return
        val base = copiesDir(context).canonicalPath + File.separator
        if (dir.canonicalPath.startsWith(base)) dir.deleteRecursively()
    }

    fun enqueue(context: Context, item: Item, folder: String) {
        val req = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(
                workDataOf(
                    "uri" to item.uri.toString(), "name" to item.name, "size" to item.size, "folder" to folder,
                ),
            )
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(TAG)
            .addTag("folder:$folder")
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("upload-" + UUID.randomUUID(), ExistingWorkPolicy.KEEP, req)
    }
}

class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val name get() = inputData.getString("name") ?: "file"

    override suspend fun getForegroundInfo(): ForegroundInfo = Notifications.foreground(
        applicationContext, Notifications.ID_UPLOADS,
        Notifications.progress(applicationContext, "Uploading to HomeDrive", name, 0, 0),
    )

    override suspend fun doWork(): Result {
        val context = applicationContext
        val session = context.session
        val uri = Uri.parse(inputData.getString("uri") ?: return Result.failure())
        val folder = inputData.getString("folder") ?: ""
        val size = inputData.getLong("size", -1)
        if (!session.signedIn) {
            Notifications.problem(context, "Upload waiting", "Sign in to HomeDrive again to upload “$name”.")
            return Result.failure()
        }
        try {
            setForeground(getForegroundInfo())
        } catch (e: Exception) {
            // Not allowed right now (Android 12+ in the background): it still runs, just without the notification.
        }
        return withContext(Dispatchers.IO) { upload(session, uri, folder, size) }
    }

    private fun upload(session: Session, uri: Uri, folder: String, sizeIn: Long): Result {
        val context = applicationContext
        var size = sizeIn
        var temp: File? = null
        try {
            session.refreshIfDue()
            val api = session.api()
            var source = uri
            if (size < 0) {
                // The app that shared it won't say how big it is: copy it to know.
                val copy = Uploads.copyForUpload(context, Uploads.Item(uri, name, size))
                temp = File(copy.uri.path!!)
                source = copy.uri
                size = copy.size
            }
            api.ensureFolder(folder)
            val input = context.contentResolver.openInputStream(source) ?: throw IOException("Couldn't read “$name”")
            var lastReport = 0L
            val saved = input.use {
                api.upload(folder, name, size, it) { sent ->
                    val now = System.currentTimeMillis()
                    if (now - lastReport > 500) {
                        lastReport = now
                        setProgressAsync(workDataOf("sent" to sent, "size" to size, "name" to name))
                        try {
                            setForegroundAsync(
                                Notifications.foreground(
                                    context, Notifications.ID_UPLOADS,
                                    Notifications.progress(context, "Uploading to HomeDrive", name, sent, size),
                                ),
                            )
                        } catch (e: Exception) {
                            // see above
                        }
                    }
                }
            }
            Uploads.finished(context, uri)
            return Result.success(workDataOf("path" to saved.path))
        } catch (e: ApiException) {
            if (e.signedOut || e.needsPairing) {
                session.reportAuthProblem(e)
                Notifications.problem(context, "Upload stopped", "Sign in to HomeDrive again, then upload “$name” again.")
                return Result.failure()
            }
            if (e.status >= 500 && e.status != 507 && runAttemptCount < 5) return Result.retry()
            Notifications.problem(context, "Couldn't upload “$name”", friendlyError(e))
            Uploads.finished(context, uri)
            return Result.failure()
        } catch (e: SecurityException) {
            Notifications.problem(context, "Couldn't upload “$name”", "HomeDrive isn't allowed to read it anymore. Share it again.")
            return Result.failure()
        } catch (e: IOException) {
            if (runAttemptCount < 8) return Result.retry()
            Notifications.problem(context, "Couldn't upload “$name”", friendlyError(e))
            Uploads.finished(context, uri)
            return Result.failure()
        } finally {
            temp?.let { Uploads.deleteCopy(context, Uri.fromFile(it)) }
        }
    }
}

/** Upload progress, as the files screen shows it. */
data class UploadsState(val running: Int, val waiting: Int, val name: String?, val sent: Long, val size: Long) {
    val active: Boolean get() = running + waiting > 0
}

fun summarize(infos: List<androidx.work.WorkInfo>): UploadsState {
    var running = 0
    var waiting = 0
    var name: String? = null
    var sent = 0L
    var size = 0L
    for (i in infos) {
        when (i.state) {
            androidx.work.WorkInfo.State.RUNNING -> {
                running++
                val p: Data = i.progress
                if (name == null) {
                    name = p.getString("name")
                    sent = p.getLong("sent", 0)
                    size = p.getLong("size", 0)
                }
            }
            androidx.work.WorkInfo.State.ENQUEUED, androidx.work.WorkInfo.State.BLOCKED -> waiting++
            else -> {}
        }
    }
    return UploadsState(running, waiting, name, sent, size)
}

package com.homedrive.app

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.BackupRules
import com.homedrive.app.core.MediaItem
import com.homedrive.app.core.friendlyError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Photo backup: copies new photos and videos from the camera (and screenshots)
 * to "Camera Uploads" in your HomeDrive. It runs by itself when new photos
 * appear and every 15 minutes, by default only on Wi-Fi. It never deletes
 * anything, on the phone or on HomeDrive.
 */
object PhotoBackup {
    private const val PERIODIC = "photo-backup"
    private const val TRIGGER = "photo-backup-trigger"
    private const val NOW = "photo-backup-now"
    const val TAG = "backup"

    /** Only one backup runs at a time (two at once would upload the same photo twice). */
    val running = Mutex()

    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    private fun granted(context: Context, p: String) =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

    /** All photos can be read. */
    fun fullAccess(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 33 -> granted(context, Manifest.permission.READ_MEDIA_IMAGES)
        else -> granted(context, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Only some photos can be read (Android 14's "Select photos"). */
    fun partialAccess(context: Context): Boolean = Build.VERSION.SDK_INT >= 34 && !fullAccess(context) &&
        granted(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

    fun canRead(context: Context) = fullAccess(context) || partialAccess(context)

    private fun constraints(context: Context, withTrigger: Boolean): Constraints {
        val b = Constraints.Builder()
            .setRequiredNetworkType(if (context.session.backupWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
        if (withTrigger) {
            b.addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            b.addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            b.setTriggerContentUpdateDelay(10, TimeUnit.SECONDS)
            b.setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
        }
        return b.build()
    }

    /** Starts (or re-plans) the backup with the current settings. */
    fun schedule(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (!context.session.backupOn) {
            stop(context)
            return
        }
        wm.enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<BackupWorker>(15, TimeUnit.MINUTES).setConstraints(constraints(context, false))
                .addTag(TAG).build(),
        )
        watchForNewPhotos(context)
    }

    /** Runs once when new photos appear (then sets itself up again). */
    fun watchForNewPhotos(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            TRIGGER, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<BackupWorker>().setConstraints(constraints(context, true))
                .setInputData(workDataOf("trigger" to true)).addTag(TAG).build(),
        )
    }

    fun runNow(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            NOW, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BackupWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .addTag(TAG)
                .build(),
        )
    }

    fun stop(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(PERIODIC)
        wm.cancelUniqueWork(TRIGGER)
        wm.cancelUniqueWork(NOW)
    }

    /** Camera photos and videos (and screenshots), as the backup sees them. */
    fun findMedia(context: Context, videos: Boolean): List<Pair<MediaItem, Uri>> {
        val out = ArrayList<Pair<MediaItem, Uri>>()
        val sources = buildList {
            add(MediaStore.Images.Media.EXTERNAL_CONTENT_URI to false)
            if (videos) add(MediaStore.Video.Media.EXTERNAL_CONTENT_URI to true)
        }
        for ((collection, isVideo) in sources) {
            val cols = mutableListOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                "datetaken", MediaStore.MediaColumns.DATE_ADDED,
            )
            val where: String
            val args: Array<String>
            if (Build.VERSION.SDK_INT >= 29) {
                cols.add(MediaStore.MediaColumns.RELATIVE_PATH)
                where = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
                args = arrayOf("DCIM/%", "Pictures/Screenshots%")
            } else {
                @Suppress("DEPRECATION")
                val data = MediaStore.MediaColumns.DATA
                where = "$data LIKE ? OR $data LIKE ?"
                args = arrayOf("%/DCIM/%", "%/Pictures/Screenshots/%")
            }
            try {
                context.contentResolver.query(collection, cols.toTypedArray(), where, args, null)?.use { c ->
                    val id = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val name = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val size = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val taken = c.getColumnIndex("datetaken")
                    val added = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                    while (c.moveToNext()) {
                        val itemId = c.getLong(id)
                        val item = MediaItem(
                            id = itemId,
                            name = BackupRules.cleanName(c.getString(name) ?: "", itemId),
                            size = c.getLong(size),
                            dateTakenMs = if (taken >= 0 && !c.isNull(taken)) c.getLong(taken) else 0,
                            dateAddedSec = c.getLong(added),
                            isVideo = isVideo,
                        )
                        out.add(item to ContentUris.withAppendedId(collection, itemId))
                    }
                }
            } catch (e: SecurityException) {
                // No permission (anymore): nothing to back up.
            }
        }
        return out
    }
}

class BackupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = Notifications.foreground(
        applicationContext, Notifications.ID_BACKUP,
        Notifications.progress(applicationContext, "Backing up photos", "Getting ready…", 0, 0),
    )

    override suspend fun doWork(): Result {
        val context = applicationContext
        val session = context.session
        try {
            if (!session.backupOn || !session.signedIn) return Result.success()
            if (!PhotoBackup.running.tryLock()) return Result.success() // another backup is already at it
            try {
                return withContext(Dispatchers.IO) { backup(context, session) }
            } finally {
                PhotoBackup.running.unlock()
            }
        } finally {
            if (inputData.getBoolean("trigger", false) && session.backupOn) PhotoBackup.watchForNewPhotos(context)
        }
    }

    private fun backup(context: Context, session: Session): Result {
        if (!PhotoBackup.canRead(context)) {
            session.backupError = "HomeDrive isn't allowed to see your photos. Turn photo backup off and on again to allow it."
            return Result.success()
        }
        val place = BackupRules.Place.decode(session.backupPlace)
        val all = PhotoBackup.findMedia(context, session.backupVideos)
        val uris = all.associate { it.first.id to it.second }
        val pending = BackupRules.pending(all.map { it.first }, place)
        if (pending.isEmpty()) {
            session.backupError = null
            return Result.success()
        }
        try {
            setForegroundAsync(getForegroundInfoNow(pending.size, 0))
        } catch (e: Exception) {
            // Not allowed in the background on newer Android: it runs anyway, without the notification.
        }
        session.refreshIfDue()
        val api = session.api()
        val folders = HashMap<String, MutableMap<String, Long>>()
        val original = Build.VERSION.SDK_INT >= 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
        try {
            for ((i, item) in pending.withIndex()) {
                if (isStopped) break
                val folder = BackupRules.folderFor(item)
                val there = folders.getOrPut(folder) {
                    try {
                        api.list(folder).filter { !it.isDir }.associate { it.name to it.size }.toMutableMap()
                    } catch (e: ApiException) {
                        if (e.status != 404) throw e
                        api.ensureFolder(folder)
                        mutableMapOf()
                    }
                }
                var uri = uris[item.id] ?: continue
                if (original && Build.VERSION.SDK_INT >= 29) {
                    uri = MediaStore.setRequireOriginal(uri) // keep where the photo was taken
                }
                if (!BackupRules.alreadyThere(item, there)) {
                    // Ask the file itself for its size: the photo list can be behind.
                    val fd = try {
                        context.contentResolver.openFileDescriptor(uri, "r")
                    } catch (e: Exception) {
                        null
                    }
                    if (fd == null) {
                        // Deleted since it was listed, or unreadable: move on.
                        session.backupPlace = BackupRules.Place(item.dateAddedSec, item.id).encode()
                        continue
                    }
                    fd.use {
                        val size = it.statSize.takeIf { s -> s >= 0 } ?: item.size
                        if (size > 0) {
                            FileInputStream(it.fileDescriptor).use { input ->
                                val saved = api.upload(folder, item.name, size, input)
                                there[saved.path.substringAfterLast('/')] = saved.size
                            }
                            session.backupCount = session.backupCount + 1
                        }
                    }
                }
                // Done with this one: the backup carries on from here next time.
                session.backupPlace = BackupRules.Place(item.dateAddedSec, item.id).encode()
                session.backupLast = System.currentTimeMillis()
                session.backupError = null
                setProgressAsync(workDataOf("done" to i + 1, "total" to pending.size))
                try {
                    setForegroundAsync(getForegroundInfoNow(pending.size, i + 1))
                } catch (e: Exception) {
                    // see above
                }
            }
            return Result.success()
        } catch (e: ApiException) {
            if (e.signedOut || e.needsPairing) {
                session.reportAuthProblem(e)
                session.backupError = "Paused until you sign in to HomeDrive again."
                Notifications.problem(context, "Photo backup paused", "Sign in to HomeDrive again to keep backing up your photos.")
                return Result.failure()
            }
            session.backupError = friendlyError(e)
            return if (e.status == 507 || e.status == 413) Result.failure() else Result.retry()
        } catch (e: IOException) {
            session.backupError = friendlyError(e)
            return Result.retry()
        } catch (e: SecurityException) {
            session.backupError = "HomeDrive isn't allowed to see your photos anymore."
            return Result.success()
        }
    }

    private fun getForegroundInfoNow(total: Int, done: Int): ForegroundInfo = Notifications.foreground(
        applicationContext, Notifications.ID_BACKUP,
        Notifications.progress(
            applicationContext, "Backing up photos",
            "${total - done} left", done.toLong(), total.toLong(),
        ),
    )
}

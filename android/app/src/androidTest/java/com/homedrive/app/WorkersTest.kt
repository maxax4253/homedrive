package com.homedrive.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.homedrive.app.core.Api
import com.homedrive.app.core.BackupRules
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID

/** Uploads, photo backup and "Share → HomeDrive", against a real HomeDrive. */
@RunWith(AndroidJUnit4::class)
class WorkersTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(*TestHomeDrive.mediaPermissions())

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val stamp = System.currentTimeMillis()
    private val photos = ArrayList<Uri>()

    @Before
    fun signIn() = TestHomeDrive.signIn(context)

    @After
    fun cleanUp() {
        context.session.backupOn = false
        PhotoBackup.stop(context)
        for (p in photos) context.contentResolver.delete(p, null, null)
    }

    @Test
    fun uploadWorkerUploadsAndCleansUp() {
        val folder = "Worker test $stamp"
        val dir = File(Uploads.copiesDir(context), UUID.randomUUID().toString()).apply { mkdirs() }
        val file = File(dir, "hello ✓.txt").apply { writeText("hello from the emulator\n".repeat(1000)) }
        val size = file.length()
        val worker = TestListenableWorkerBuilder<UploadWorker>(context)
            .setInputData(
                workDataOf("uri" to Uri.fromFile(file).toString(), "name" to file.name, "size" to size, "folder" to folder),
            )
            .build()
        val result = runBlocking { worker.doWork() }
        assertTrue("upload result: $result", result is ListenableWorker.Result.Success)

        val api = TestHomeDrive.api(context)
        val listed = api.list(folder)
        assertEquals(listOf("hello ✓.txt"), listed.map { it.name })
        assertEquals(size, listed[0].size)
        assertFalse("the temporary copy is deleted", dir.exists())
        api.delete(folder)
    }

    @Test
    fun uploadWorkerGivesUpOnAMissingFile() {
        val missing = File(Uploads.copiesDir(context), UUID.randomUUID().toString() + "/gone.txt")
        val worker = TestListenableWorkerBuilder<UploadWorker>(context)
            .setInputData(workDataOf("uri" to Uri.fromFile(missing).toString(), "name" to "gone.txt", "size" to 10L, "folder" to ""))
            .setRunAttemptCount(8)
            .build()
        val result = runBlocking { worker.doWork() }
        assertTrue("result: $result", result is ListenableWorker.Result.Failure)
    }

    @Test
    fun photoBackupBacksUpNewPhotosOnce() {
        val session = context.session
        val name = "homedrive-test-$stamp.jpg"
        val (uri, size) = TestHomeDrive.addPhoto(context, name)
        photos.add(uri)
        val (added, id) = TestHomeDrive.placeOf(context, uri)

        // Back up from just before this photo (other photos on the emulator are left alone).
        session.backupPlace = BackupRules.Place(added, id - 1).encode()
        session.backupCount = 0
        session.backupError = null
        session.backupVideos = false
        session.backupOn = true

        val first = runBlocking { TestListenableWorkerBuilder<BackupWorker>(context).build().doWork() }
        assertTrue("backup result: $first", first is ListenableWorker.Result.Success)
        assertEquals(null, session.backupError)
        assertEquals(1, session.backupCount)

        val api = TestHomeDrive.api(context)
        val found = api.search(name)
        assertEquals(1, found.size)
        assertTrue(found[0].path, found[0].path.startsWith(BackupRules.ROOT + "/"))
        assertEquals(size, found[0].size)

        // Again: nothing new, nothing uploaded twice.
        val second = runBlocking { TestListenableWorkerBuilder<BackupWorker>(context).build().doWork() }
        assertTrue(second is ListenableWorker.Result.Success)
        assertEquals(1, session.backupCount)
        assertEquals(1, api.search(name).size)

        // Starting over ("all photos" again, e.g. after reinstalling): it's recognized as already there.
        session.backupPlace = BackupRules.Place(added, id - 1).encode()
        val third = runBlocking { TestListenableWorkerBuilder<BackupWorker>(context).build().doWork() }
        assertTrue(third is ListenableWorker.Result.Success)
        assertEquals(1, session.backupCount)
        assertEquals(1, api.search(name).size)

        api.delete(found[0].path)
    }

    @Test
    fun photoBackupDoesNothingWhenOff() {
        val session = context.session
        val (uri, _) = TestHomeDrive.addPhoto(context, "homedrive-off-$stamp.jpg")
        photos.add(uri)
        val (added, id) = TestHomeDrive.placeOf(context, uri)
        session.backupPlace = BackupRules.Place(added, id - 1).encode()
        session.backupOn = false
        val result = runBlocking { TestListenableWorkerBuilder<BackupWorker>(context).build().doWork() }
        assertTrue(result is ListenableWorker.Result.Success)
        assertTrue(TestHomeDrive.api(context).search("homedrive-off-$stamp").isEmpty())
    }

    @Test
    fun sharingFromAnotherAppUploads() {
        val name = "shared-$stamp.jpg"
        val (uri, size) = TestHomeDrive.addPhoto(context, name)
        photos.add(uri)
        val folder = "Shared test $stamp"
        TestHomeDrive.api(context).ensureFolder(folder)

        val shared = Shared.from(context, Intent(Intent.ACTION_SEND).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, uri))
        assertEquals(listOf(uri), shared.uris)
        assertEquals(1, shared.saveTo(context, folder) {})

        // The real background upload runs and finishes.
        val wm = WorkManager.getInstance(context)
        TestHomeDrive.waitFor("the shared upload to finish", 90_000) {
            wm.getWorkInfosByTag("folder:$folder").get().any { it.state == WorkInfo.State.SUCCEEDED }
        }
        val listed = TestHomeDrive.api(context).list(folder)
        assertEquals(listOf(name), listed.map { it.name })
        assertEquals(size, listed[0].size)
        TestHomeDrive.api(context).delete(folder)
    }

    @Test
    fun sharingTextSavesANote() {
        val folder = "Note test $stamp"
        TestHomeDrive.api(context).ensureFolder(folder)
        val shared = Shared.from(context, Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "remember the milk"))
        assertEquals(1, shared.count)
        assertEquals(1, shared.saveTo(context, folder) {})
        val wm = WorkManager.getInstance(context)
        TestHomeDrive.waitFor("the note to upload", 90_000) {
            wm.getWorkInfosByTag("folder:$folder").get().any { it.state == WorkInfo.State.SUCCEEDED }
        }
        val listed = TestHomeDrive.api(context).list(folder)
        assertEquals(1, listed.size)
        assertTrue(listed[0].name, listed[0].name.startsWith("Note ") && listed[0].name.endsWith(".txt"))
        TestHomeDrive.api(context).delete(folder)
    }

    @Test
    fun openingAFileDownloadsItOnceAndPicturesGetPreviews() {
        val api = TestHomeDrive.api(context)
        val folder = "Open test $stamp"
        api.ensureFolder(folder)
        val png = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==", Base64.DEFAULT,
        )
        api.upload(folder, "dot.png", png.size.toLong(), ByteArrayInputStream(png))
        val entry = api.list(folder).single()

        var progress = 0f
        val file = OpenFiles.download(context, api, entry) { progress = it }
        assertArrayEquals(png, file.readBytes())
        assertEquals(1f, progress, 0.001f)
        // Opening it again uses the copy already on the phone (no download: HomeDrive needn't even be reachable).
        val unreachable = Api("http://127.0.0.1:9", api.token, api.deviceKey)
        assertEquals(file, OpenFiles.download(context, unreachable, entry) {})
        // Other apps get it through HomeDrive's own file sharing, never a raw path.
        val view = OpenFiles.viewIntent(context, file, entry.mime)
        assertEquals("content", view.data!!.scheme)
        assertEquals(context.packageName + ".files", view.data!!.authority)
        assertEquals("image/png", view.type)

        val preview = runBlocking { Thumbs.load(context, api, entry, 128) }
        assertNotNull(preview)
        assertEquals(preview, Thumbs.cached(entry, 128))
        api.delete(folder)
    }

    @Test
    fun sharingNeverTakesThisAppsOwnFiles() {
        // Another app trying to get HomeDrive to upload its own private files.
        val secrets = Uri.fromFile(File(context.applicationInfo.dataDir, "shared_prefs/homedrive-secrets.xml"))
        val own = Uri.parse("content://${context.packageName}.files/open/x")
        val shared = Shared.from(
            context,
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(secrets, own)),
        )
        assertEquals(0, shared.count)
    }
}

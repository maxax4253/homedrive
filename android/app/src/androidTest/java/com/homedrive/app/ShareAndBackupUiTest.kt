package com.homedrive.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** "Share → Save to HomeDrive" and turning on photo backup, through their screens. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ShareAndBackupUiTest {
    @get:Rule
    val compose = createEmptyComposeRule()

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
    fun shareSheetSavesIntoTheChosenFolder() {
        val name = "shared-ui-$stamp.jpg"
        val (uri, size) = TestHomeDrive.addPhoto(context, name)
        photos.add(uri)
        val folder = "Share UI test $stamp"
        TestHomeDrive.api(context).ensureFolder("$folder/Inside")
        context.session.shareFolder = folder

        val intent = Intent(context, ShareActivity::class.java)
            .setAction(Intent.ACTION_SEND)
            .setType("image/jpeg")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val scenario = ActivityScenario.launch<ShareActivity>(intent)
        try {
            TestHomeDrive.showingScreenOnFailure(compose) { shareSteps(folder, name, size) }
        } finally {
            scenario.close()
            TestHomeDrive.api(context).delete(folder)
        }
    }

    private fun shareSteps(folder: String, name: String, size: Long) {
        run {
            // It opens in the folder used last time; go into a folder inside it, and save there.
            compose.waitUntilAtLeastOneExists(hasTestTag("folder:Inside"), 20_000)
            compose.onNodeWithTag("folder:Inside").performClick()
            compose.waitUntilAtLeastOneExists(hasText("My files/$folder/Inside"), 20_000)
            compose.onNodeWithTag("save-here").performClick()

            val wm = WorkManager.getInstance(context)
            TestHomeDrive.waitFor("the shared photo to upload", 90_000) {
                wm.getWorkInfosByTag("folder:$folder/Inside").get().any { it.state == WorkInfo.State.SUCCEEDED }
            }
            val listed = TestHomeDrive.api(context).list("$folder/Inside")
            assertEquals(listOf(name), listed.map { it.name })
            assertEquals(size, listed[0].size)
            assertEquals("$folder/Inside", context.session.shareFolder) // remembered for next time
        }
    }

    @Test
    fun turningOnPhotoBackupBacksUpThePhotos() {
        val name = "backup-ui-$stamp.jpg"
        val (uri, size) = TestHomeDrive.addPhoto(context, name)
        photos.add(uri)
        val session = context.session
        session.backupOn = false
        session.backupVideos = false

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            TestHomeDrive.showingScreenOnFailure(compose) { backupSteps(name, size) }
        } finally {
            scenario.close()
        }
    }

    private fun backupSteps(name: String, size: Long) {
        val session = context.session
        run {
            compose.waitUntilAtLeastOneExists(hasTestTag("tab-settings"), 20_000)
            compose.onNodeWithTag("tab-settings").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("settings"), 10_000)
            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("backup-switch"))
            compose.onNodeWithTag("backup-switch").performClick()
            // Photos are allowed already, so it asks straight away which photos to back up.
            compose.waitUntilAtLeastOneExists(hasTestTag("backup-all"), 10_000)
            compose.onNodeWithTag("backup-all").performClick()
            assertTrue(session.backupOn)

            val api = TestHomeDrive.api(context)
            TestHomeDrive.waitFor("the photo to be backed up", 120_000) { api.search(name).isNotEmpty() }
            val found = api.search(name).single()
            assertTrue(found.path, found.path.startsWith("Camera Uploads/"))
            assertEquals(size, found.size)

            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("backup-switch"))
            compose.onNodeWithTag("backup-switch").performClick()
            assertFalse(session.backupOn)
            api.delete(found.path)
        }
    }
}

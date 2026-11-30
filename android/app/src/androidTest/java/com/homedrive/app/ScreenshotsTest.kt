package com.homedrive.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.homedrive.app.core.SignIn
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Pictures of each screen, to look at (CI prints them into its log). Runs only
 * when asked: -Pandroid.testInstrumentationRunnerArguments.screenshots=true
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ScreenshotsTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(*TestHomeDrive.mediaPermissions())

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun shot(name: String) {
        compose.waitForIdle()
        Thread.sleep(700) // let animations and pictures settle
        val full = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, full.width / 2, full.height / 2, true)
        val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/HomeDriveShots")
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    }

    private fun picture(color: Int, label: String): ByteArray {
        val b = Bitmap.createBitmap(480, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(color)
        c.drawText(label, 40f, 200f, Paint().apply { this.color = Color.WHITE; textSize = 64f; isAntiAlias = true })
        return ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }

    @Test
    fun everyScreen() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("screenshots") == "true")
        assumeTrue(Build.VERSION.SDK_INT >= 29)

        // Some files to show.
        TestHomeDrive.signIn(context)
        val api = TestHomeDrive.api(context)
        for (f in api.list("")) api.delete(f.path)
        api.ensureFolder("Documents")
        api.ensureFolder("Photos")
        api.ensureFolder("School/Fall 2026")
        for ((i, c) in listOf(0xFF3F7FBF, 0xFFE0703C, 0xFF4CA36B, 0xFF8E5DB8).withIndex()) {
            val p = picture(c.toInt(), "Photo ${i + 1}")
            api.upload("Photos", "IMG_20261129_${1200 + i}.jpg", p.size.toLong(), ByteArrayInputStream(p))
        }
        val beach = picture(0xFF2B9BD6.toInt(), "Beach")
        api.upload("", "Beach.jpg", beach.size.toLong(), ByteArrayInputStream(beach))
        val notes = "Groceries\n- milk\n- eggs\n".toByteArray()
        api.upload("", "Notes.txt", notes.size.toLong(), ByteArrayInputStream(notes))
        val report = ByteArray(2_400_000) { (it % 251).toByte() }
        api.upload("Documents", "Lab report.pdf", report.size.toLong(), ByteArrayInputStream(report))
        api.upload("", "Lab report.pdf", report.size.toLong(), ByteArrayInputStream(report))
        api.star("Photos", true)

        // The sign-in screen: signed out on this phone only, then back (no new pairing needed).
        val session = context.session
        val keep = SignIn(session.api().token, session.deviceKey, session.deviceId, TestHomeDrive.USER, true)
        val server = session.server
        session.signOut()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitUntilAtLeastOneExists(hasTestTag("signin"), 20_000)
            compose.onNodeWithTag("address").performTextClearance()
            compose.onNodeWithTag("address").performTextInput("homedrive.tail92b8fb.ts.net")
            compose.onNodeWithTag("name").performTextClearance()
            compose.onNodeWithTag("name").performTextInput(TestHomeDrive.USER)
            shot("01-sign-in")

            session.saveSignIn(server, keep)
            compose.waitUntilAtLeastOneExists(hasTestTag("entry:Beach.jpg"), 20_000)
            shot("02-files")

            compose.onNodeWithContentDescription("More for Beach.jpg").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("action-rename"), 10_000)
            shot("03-actions")
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent 4").close()
            compose.waitUntilDoesNotExist(hasTestTag("action-rename"), 10_000)

            compose.onNodeWithTag("entry:Photos").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("entry:IMG_20261129_1203.jpg"), 20_000)
            shot("04-photos")
            compose.onNodeWithContentDescription("Back").performClick()

            compose.onNodeWithTag("add").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("add-folder"), 10_000)
            shot("05-add")
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("input keyevent 4").close()
            compose.waitUntilDoesNotExist(hasTestTag("add-folder"), 10_000)

            compose.onNodeWithTag("tab-starred").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("entry:Photos"), 20_000)
            shot("06-starred")

            compose.onNodeWithTag("tab-settings").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Your files", substring = true), 20_000)
            shot("07-settings")
            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("backup-switch"))
            compose.onNodeWithTag("backup-switch").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("backup-new"), 10_000)
            shot("08-backup-question")
            compose.onNodeWithTag("backup-new").performClick()
            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("backup-now"))
            shot("09-backup-on")
            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("signout"))
            shot("10-settings-bottom")
            context.session.backupOn = false
            PhotoBackup.stop(context)

            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("add-device"))
            compose.onNodeWithTag("add-device").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("pair-code"), 10_000)
            shot("11-pair-code")
        } finally {
            scenario.close()
        }

        // Dark mode.
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cmd uimode night yes").close()
        Thread.sleep(1500)
        val dark = ActivityScenario.launch(MainActivity::class.java)
        try {
            compose.waitUntilAtLeastOneExists(hasTestTag("entry:Beach.jpg"), 20_000)
            shot("12-files-dark")
        } finally {
            dark.close()
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand("cmd uimode night no").close()
        }

        // "Share → Save to HomeDrive" from another app.
        val (photo, _) = TestHomeDrive.addPhoto(context, "shot-share-${System.currentTimeMillis()}.jpg")
        context.session.shareFolder = ""
        val share = ActivityScenario.launch<ShareActivity>(
            Intent(context, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, photo),
        )
        try {
            compose.waitUntilAtLeastOneExists(hasTestTag("folder:Photos"), 20_000)
            shot("13-share")
        } finally {
            share.close()
            context.contentResolver.delete(photo, null, null)
        }
    }
}

package com.homedrive.app

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.test.platform.app.InstrumentationRegistry
import com.homedrive.app.core.Api
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * The HomeDrive server these tests talk to. CI starts one on the computer
 * running the emulator (10.0.2.2 is that computer, seen from the emulator) and
 * passes pairing codes in:
 *
 *   gradle connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.server=http://10.0.2.2:8095 \
 *     -Pandroid.testInstrumentationRunnerArguments.codes=123456,234567
 */
object TestHomeDrive {
    const val USER = "max"
    const val PASSWORD = "longpassword1"

    private val args get() = InstrumentationRegistry.getArguments()
    val server: String get() = args.getString("server") ?: "http://10.0.2.2:8095"
    private val used = AtomicInteger(0)

    fun nextCode(): String {
        val codes = (args.getString("codes") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val i = used.getAndIncrement()
        check(i < codes.size) { "Out of pairing codes: pass more in the 'codes' test argument" }
        return codes[i]
    }

    /** Signs the app in (without the sign-in screen), unless it already is. */
    fun signIn(context: Context) {
        val session = context.session
        if (session.signedIn && session.server == server) {
            try {
                session.api().me()
                return
            } catch (e: Exception) {
                // fall through and pair again
            }
        }
        val signIn = Api(server).pair(nextCode(), USER, PASSWORD, "Test emulator (Android)")
        session.saveSignIn(server, signIn)
    }

    fun api(context: Context): Api = context.session.api()

    fun mediaPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION,
        )
        Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** Puts a new photo in the camera roll (as if just taken), and returns it with its size. */
    fun addPhoto(context: Context, name: String): Pair<Uri, Long> {
        val bitmap = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF3366CC.toInt())
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/HomeDriveTest")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri to bytes.size.toLong()
    }

    /** Date added (seconds) and id of a photo, as the backup sees them. */
    fun placeOf(context: Context, uri: Uri): Pair<Long, Long> {
        context.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.DATE_ADDED, MediaStore.MediaColumns._ID), null, null, null,
        )!!.use { c ->
            check(c.moveToFirst())
            return c.getLong(0) to c.getLong(1)
        }
    }

    /** What's on screen, for failure messages (the test report is all CI shows). */
    fun describeScreen(compose: ComposeTestRule): String = try {
        compose.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().joinToString("\n---\n") { root ->
            buildString {
                fun walk(n: SemanticsNode, depth: Int) {
                    val texts = n.config.getOrNull(SemanticsProperties.Text)?.joinToString { it.text }
                    val tag = n.config.getOrNull(SemanticsProperties.TestTag)
                    val desc = n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                    val edit = n.config.getOrNull(SemanticsProperties.EditableText)?.text
                    val line = listOfNotNull(tag?.let { "#$it" }, texts?.let { "\"$it\"" }, edit?.let { "edit=\"$it\"" }, desc?.let { "($it)" })
                    if (line.isNotEmpty()) append("  ".repeat(depth)).append(line.joinToString(" ")).append('\n')
                    n.children.forEach { walk(it, depth + 1) }
                }
                walk(root, 0)
            }
        }
    } catch (e: Throwable) {
        "(couldn't read the screen: $e)"
    }

    /** Runs a UI test's steps; if one fails, the message also says what was on screen. */
    fun <T> showingScreenOnFailure(compose: ComposeTestRule, steps: () -> T): T = try {
        steps()
    } catch (t: Throwable) {
        throw AssertionError("${t.message}\n\nOn screen:\n${describeScreen(compose)}", t)
    }

    fun waitFor(what: String, timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Timed out waiting for: $what" }
            Thread.sleep(250)
        }
    }
}

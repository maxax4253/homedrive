package com.homedrive.app

import android.content.Context
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.homedrive.app.ui.signOutHere
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The app the way a person uses it: sign in, then work with files, the trash, devices, and sign out. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppUiTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun ComposeTestRule.waitForTag(tag: String, timeoutMs: Long = 20_000) =
        waitUntilAtLeastOneExists(hasTestTag(tag), timeoutMs)

    private fun ComposeTestRule.waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 20_000) =
        waitUntilAtLeastOneExists(hasText(text, substring = substring), timeoutMs)

    private fun ComposeTestRule.type(tag: String, text: String) {
        onNodeWithTag(tag).performTextClearance()
        onNodeWithTag(tag).performTextInput(text)
    }

    /** What's on screen, for the failure message (the test report is all CI shows). */
    private fun screen(): String = try {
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

    @Test
    fun signInThenFilesTrashDevicesAndSignOut() {
        runBlocking { signOutHere(context) }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            steps()
        } catch (t: Throwable) {
            throw AssertionError("${t.message}\n\nOn screen:\n${screen()}", t)
        } finally {
            scenario.close()
        }
    }

    private fun steps() {
        run {
            val folder = "UI test ${System.currentTimeMillis()}"
            val code = TestHomeDrive.nextCode()

            // A wrong password is caught (and doesn't use up the pairing code).
            compose.waitForTag("signin")
            compose.type("address", TestHomeDrive.server.removePrefix("http://"))
            compose.type("name", TestHomeDrive.USER)
            compose.type("password", "not the password")
            compose.type("code", code)
            compose.onNodeWithTag("signin").performScrollTo().performClick()
            compose.waitForText("That name or password isn't right.")

            // The right one signs in.
            compose.type("password", TestHomeDrive.PASSWORD)
            compose.onNodeWithTag("signin").performScrollTo().performClick()
            compose.waitForText("My files")

            // New folder.
            compose.onNodeWithTag("add").performClick()
            compose.waitForTag("add-folder")
            compose.onNodeWithTag("add-folder").performClick()
            compose.waitForTag("dialog-text")
            compose.type("dialog-text", folder)
            compose.onNodeWithTag("dialog-ok").performClick()
            compose.waitForTag("entry:$folder")

            // Into it and back out.
            compose.onNodeWithTag("entry:$folder").performClick()
            compose.waitForText("This folder is empty")
            compose.onNodeWithContentDescription("Back").performClick()
            compose.waitForTag("entry:$folder")

            // Rename.
            val renamed = "$folder renamed"
            compose.onNodeWithContentDescription("More for $folder").performClick()
            compose.waitForTag("action-rename")
            compose.onNodeWithTag("action-rename").performClick()
            compose.waitForTag("dialog-text")
            compose.type("dialog-text", renamed)
            compose.onNodeWithTag("dialog-ok").performClick()
            compose.waitForTag("entry:$renamed")

            // Star it, and find it under Starred.
            compose.onNodeWithContentDescription("More for $renamed").performClick()
            compose.waitForTag("action-star")
            compose.onNodeWithTag("action-star").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("entry:$renamed") and hasContentDescription("Starred"), 20_000)
            compose.onNodeWithTag("tab-starred").performClick()
            compose.waitForTag("entry:$renamed")
            compose.onNodeWithTag("tab-files").performClick()
            compose.waitForTag("entry:$renamed")

            // Move to trash.
            compose.onNodeWithContentDescription("More for $renamed").performClick()
            compose.waitForTag("action-delete")
            compose.onNodeWithTag("action-delete").performClick()
            compose.waitForTag("confirm-delete")
            compose.onNodeWithTag("confirm-delete").performClick()
            compose.waitUntilDoesNotExist(hasTestTag("entry:$renamed"), 20_000)

            // Put it back from the trash.
            compose.onNodeWithTag("tab-settings").performClick()
            compose.waitForTag("trash")
            compose.onNodeWithTag("trash").performClick()
            compose.waitForTag("trash:$renamed")
            compose.onNode(hasText("Put back") and hasAnyAncestor(hasTestTag("trash:$renamed")), useUnmergedTree = true).performClick()
            compose.waitForText("Put back in My files")
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("tab-files").performClick()
            compose.waitForTag("entry:$renamed")

            // A pairing code for another device.
            compose.onNodeWithTag("tab-settings").performClick()
            compose.waitForTag("add-device")
            compose.onNodeWithTag("add-device").performClick()
            compose.waitForTag("pair-code")
            compose.onNodeWithTag("pair-code").assertIsDisplayed()
            compose.onNodeWithText("Done").performClick()

            // Clean up, then sign out: back to the sign-in screen, which now asks for a code.
            TestHomeDrive.api(context).delete(renamed)
            compose.onNodeWithTag("settings").performScrollToNode(hasTestTag("signout"))
            compose.onNodeWithTag("signout").performClick()
            compose.waitForTag("confirm-signout")
            compose.onNodeWithTag("confirm-signout").performClick()
            compose.waitForTag("signin")
            compose.waitForTag("code")
            assertTrue(!context.session.signedIn)
        }
    }
}

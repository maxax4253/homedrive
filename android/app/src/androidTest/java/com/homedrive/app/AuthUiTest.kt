package com.homedrive.app

import android.content.Context
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.homedrive.app.core.SignIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** When a sign-in stops working: the app says why, and asks only for what's needed. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AuthUiTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun phoneRemovedFromHomeDriveAsksForANewCode() {
        TestHomeDrive.signIn(context)
        val session = context.session
        // Removed on another device (Settings → Devices).
        TestHomeDrive.api(context).removeDevice(session.deviceId)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            TestHomeDrive.showingScreenOnFailure(compose) {
                compose.waitUntilAtLeastOneExists(hasText("This phone was removed from your HomeDrive", substring = true), 20_000)
                compose.waitUntilAtLeastOneExists(hasTestTag("code"), 5_000) // a new pairing code is needed
                assertTrue(!session.signedIn)
                assertEquals("", session.deviceKey)
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun expiredSignInNeedsOnlyThePassword() {
        TestHomeDrive.signIn(context)
        val session = context.session
        val server = session.server
        // The sign-in runs out (or the password was changed elsewhere): this phone stays paired.
        session.saveSignIn(server, SignIn("not-a-real-sign-in", "", "", TestHomeDrive.USER, true))

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            TestHomeDrive.showingScreenOnFailure(compose) { expiredSteps() }
        } finally {
            scenario.close()
        }
    }

    private fun expiredSteps() {
        val session = context.session
        run {
            compose.waitUntilAtLeastOneExists(hasText("Your sign-in ran out", substring = true), 20_000)
            assertTrue("no pairing code asked for", compose.onAllNodes(hasTestTag("code")).fetchSemanticsNodes().isEmpty())
            compose.onNodeWithTag("password").performTextClearance()
            compose.onNodeWithTag("password").performTextInput(TestHomeDrive.PASSWORD)
            compose.onNodeWithTag("signin").performScrollTo().performClick()
            compose.waitUntilAtLeastOneExists(hasText("My files"), 20_000)
            assertTrue(session.signedIn)
            assertEquals(TestHomeDrive.USER, TestHomeDrive.api(context).me().username)
        }
    }
}

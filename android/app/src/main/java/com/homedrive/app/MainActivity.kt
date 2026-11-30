package com.homedrive.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.homedrive.app.ui.FilesTab
import com.homedrive.app.ui.HomeDriveTheme
import com.homedrive.app.ui.ListTab
import com.homedrive.app.ui.SettingsTab
import com.homedrive.app.ui.SignInScreen
import com.homedrive.app.ui.TrashScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { HomeDriveTheme { AppRoot() } }
    }
}

/** The sign-in screen, or the app once signed in. */
@Composable
fun AppRoot() {
    val session = LocalContext.current.session
    val changes by session.changes.collectAsState()
    // Read again whenever the sign-in changes (signed in, out, or it stopped working).
    val signedIn = remember(changes) { session.signedIn }
    if (signedIn) MainScreen() else SignInScreen(onSignedIn = {})
}

private data class Tab(val label: String, val on: androidx.compose.ui.graphics.vector.ImageVector, val off: androidx.compose.ui.graphics.vector.ImageVector)

private val tabs = listOf(
    Tab("Files", Icons.Filled.Folder, Icons.Outlined.Folder),
    Tab("Recent", Icons.Filled.Schedule, Icons.Outlined.Schedule),
    Tab("Starred", Icons.Filled.Star, Icons.Outlined.Star),
    Tab("Settings", Icons.Filled.Settings, Icons.Outlined.Settings),
)

@Composable
fun MainScreen() {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var path by rememberSaveable { mutableStateOf("") }
    var trash by rememberSaveable { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }

    // Keep the sign-in fresh, and make sure photo backup is scheduled (it survives
    // restarts on its own, but settings may have changed in an update).
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { context.session.refreshIfDue() }
        if (context.session.backupOn) PhotoBackup.schedule(context)
    }

    // Back from another tab goes to Files first.
    BackHandler(enabled = tab != 0) { tab = 0 }

    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = {
                            if (tab == i && i == 0) path = "" // tapping Files again goes to the top
                            if (i == 3) trash = false
                            tab = i
                        },
                        icon = { Icon(if (tab == i) t.on else t.off, contentDescription = null) },
                        label = { Text(t.label) },
                        modifier = Modifier.testTag("tab-" + t.label.lowercase()),
                    )
                }
            }
        },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(bottom = padding.calculateBottomPadding())) {
            when (tab) {
                0 -> FilesTab(path = path, onPath = { path = it }, snackbar = snackbar)
                1 -> ListTab("Recent", starred = false, snackbar = snackbar) { folder -> path = folder; tab = 0 }
                2 -> ListTab("Starred", starred = true, snackbar = snackbar) { folder -> path = folder; tab = 0 }
                else -> if (trash) {
                    TrashScreen(onBack = { trash = false }, snackbar = snackbar)
                } else {
                    SettingsTab(snackbar = snackbar, onTrash = { trash = true })
                }
            }
        }
    }
}

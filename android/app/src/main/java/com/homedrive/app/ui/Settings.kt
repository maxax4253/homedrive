package com.homedrive.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.homedrive.app.BuildConfig
import com.homedrive.app.PhotoBackup
import com.homedrive.app.Uploads
import com.homedrive.app.core.BackupRules
import com.homedrive.app.core.Me
import com.homedrive.app.core.PairCode
import com.homedrive.app.core.TrashItem
import com.homedrive.app.core.Updates
import com.homedrive.app.core.formatSize
import com.homedrive.app.core.friendlyError
import com.homedrive.app.session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The photo backup settings and status, read fresh every couple of seconds. */
private data class BackupView(
    val on: Boolean,
    val wifiOnly: Boolean,
    val videos: Boolean,
    val count: Int,
    val last: Long,
    val error: String?,
    val canRead: Boolean,
    val partial: Boolean,
)

private fun backupView(context: Context): BackupView {
    val s = context.session
    return BackupView(
        s.backupOn, s.backupWifiOnly, s.backupVideos, s.backupCount, s.backupLast, s.backupError,
        PhotoBackup.canRead(context), PhotoBackup.partialAccess(context),
    )
}

/** Checked once each time the app starts. */
private object UpdateCheck {
    var done = false
    var available: Updates.Available? = null
}

fun openUrl(context: Context, url: String): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    true
} catch (e: ActivityNotFoundException) {
    false
}

private fun openAppSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    } catch (e: ActivityNotFoundException) {
        // Very unusual phone: nothing to open.
    }
}

/** Signs this phone out: it's removed from your HomeDrive, and nothing of yours stays on it. */
suspend fun signOutHere(context: Context) {
    val session = context.session
    withContext(Dispatchers.IO) {
        try {
            val id = session.deviceId
            if (id.isNotEmpty() && session.signedIn) session.api().removeDevice(id)
        } catch (e: Exception) {
            // Offline: it can be removed from another device later.
        }
        session.backupOn = false
        session.backupError = null
        PhotoBackup.stop(context)
        WorkManager.getInstance(context).cancelAllWorkByTag(Uploads.TAG)
        for (dir in listOf("open", "thumbs")) File(context.cacheDir, dir).deleteRecursively()
        Uploads.copiesDir(context).deleteRecursively()
    }
    session.signOut()
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 4.dp),
    )
}

@Composable
private fun SwitchRow(title: String, text: String?, checked: Boolean, enabled: Boolean = true, tag: String, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.clickable(enabled = enabled) { onChange(!checked) }.testTag(tag),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(title) },
        supportingContent = if (text != null) {
            { Text(text) }
        } else {
            null
        },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsTab(snackbar: SnackbarHostState, onTrash: () -> Unit) {
    val context = LocalContext.current
    val session = context.session
    val scope = rememberCoroutineScope()

    val me by produceState<Me?>(null) {
        val result = try {
            homedrive(context) { it.me() }
        } catch (e: Exception) {
            null
        }
        value = result
    }

    // Photo backup
    val backupFlow = remember { WorkManager.getInstance(context).getWorkInfosByTagFlow(PhotoBackup.TAG) }
    val backupWork by backupFlow.collectAsStateWithLifecycle(emptyList())
    val running = backupWork.firstOrNull { it.state == WorkInfo.State.RUNNING }
    var backup by remember { mutableStateOf(backupView(context)) }
    LaunchedEffect(backupWork) {
        while (true) {
            backup = backupView(context)
            delay(2000)
        }
    }
    var chooseStart by remember { mutableStateOf(false) }
    val askPhotos = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        backup = backupView(context)
        if (PhotoBackup.canRead(context)) {
            if (!session.backupOn) chooseStart = true
        } else {
            scope.launch {
                val r = snackbar.showSnackbar(
                    "Photo backup needs to see your photos. Allow it in this phone's settings.",
                    actionLabel = "Settings", duration = SnackbarDuration.Long,
                )
                if (r == SnackbarResult.ActionPerformed) openAppSettings(context)
            }
        }
    }
    fun photoPermissions(): Array<String> =
        PhotoBackup.permissions() + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray<String>()

    fun startBackup(all: Boolean) {
        val nowSec = System.currentTimeMillis() / 1000
        session.backupPlace = if (all) BackupRules.Place.START.encode() else BackupRules.Place.now(nowSec).encode()
        session.backupCount = 0
        session.backupError = null
        session.backupOn = true
        PhotoBackup.schedule(context)
        if (all) PhotoBackup.runNow(context)
        backup = backupView(context)
    }

    // Other dialogs
    var pairCode by remember { mutableStateOf<PairCode?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf(UpdateCheck.available) }
    var checkingUpdate by remember { mutableStateOf(false) }

    fun checkForUpdate(quiet: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        scope.launch {
            try {
                val found = withContext(Dispatchers.IO) { Updates.check(BuildConfig.VERSION_NAME) }
                UpdateCheck.done = true
                UpdateCheck.available = found
                update = found
                if (!quiet && found == null) snackbar.showSnackbar("You have the newest version.")
            } catch (e: Exception) {
                if (!quiet) snackbar.showSnackbar("Couldn't check for updates: " + friendlyError(e))
            } finally {
                checkingUpdate = false
            }
        }
    }
    LaunchedEffect(Unit) { if (!UpdateCheck.done) checkForUpdate(quiet = true) }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Settings", fontWeight = FontWeight.SemiBold) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        LazyColumn(modifier = Modifier.padding(padding).fillMaxSize().testTag("settings"), contentPadding = PaddingValues(bottom = 32.dp)) {
            // ---------------------------------------------------------------- account
            item {
                Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier.size(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            session.username.take(1).uppercase(),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Spacer(Modifier.size(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            session.username + if (session.isAdmin) " · admin" else "",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            session.server.removePrefix("https://"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                me?.let { m ->
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                        if (m.quota && m.total > 0) {
                            Text("${formatSize(m.used)} of ${formatSize(m.total)} used", style = MaterialTheme.typography.bodyMedium)
                            Spacer(Modifier.height(6.dp))
                            LinearProgressIndicator(
                                progress = { (m.used.toFloat() / m.total).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            Text("Your files: ${formatSize(m.driveUsed)}", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "${formatSize(m.free)} free on your HomeDrive",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
            item {
                ListItem(
                    modifier = Modifier.clickable {
                        if (!openUrl(context, session.server)) scope.launch { snackbar.showSnackbar("No web browser on this phone.") }
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null) },
                    headlineContent = { Text("Open HomeDrive in the browser") },
                    supportingContent = { Text("Version history, share links, and more") },
                )
                ListItem(
                    modifier = Modifier.clickable(onClick = onTrash).testTag("trash"),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.Filled.Delete, contentDescription = null) },
                    headlineContent = { Text("Trash") },
                    supportingContent = { Text("Put back things you deleted") },
                )
                ListItem(
                    modifier = Modifier.clickable {
                        scope.launch {
                            try {
                                pairCode = homedrive(context) { it.newPairCode() }
                            } catch (e: Exception) {
                                snackbar.showSnackbar(friendlyError(e))
                            }
                        }
                    }.testTag("add-device"),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.Filled.Devices, contentDescription = null) },
                    headlineContent = { Text("Add a device") },
                    supportingContent = { Text("Get a pairing code to sign in on another phone or computer") },
                )
            }

            // ---------------------------------------------------------------- photo backup
            item {
                HorizontalDivider(modifier = Modifier.padding(top = 12.dp))
                SectionTitle("Photo backup")
                SwitchRow(
                    title = "Back up photos",
                    text = "Copies new photos and videos from your camera to “Camera Uploads” in your HomeDrive. " +
                        "Never deletes anything.",
                    checked = backup.on,
                    tag = "backup-switch",
                ) { on ->
                    if (on) {
                        if (PhotoBackup.canRead(context)) chooseStart = true else askPhotos.launch(photoPermissions())
                    } else {
                        session.backupOn = false
                        PhotoBackup.stop(context)
                        backup = backupView(context)
                    }
                }
                if (backup.on) {
                    SwitchRow(
                        title = "Only on Wi-Fi",
                        text = "Doesn't use your mobile data",
                        checked = backup.wifiOnly,
                        tag = "backup-wifi",
                    ) {
                        session.backupWifiOnly = it
                        PhotoBackup.schedule(context)
                        backup = backupView(context)
                    }
                    SwitchRow(title = "Include videos", text = null, checked = backup.videos, tag = "backup-videos") {
                        session.backupVideos = it
                        backup = backupView(context)
                    }
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val progress = running?.progress
                        val total = progress?.getInt("total", 0) ?: 0
                        val done = progress?.getInt("done", 0) ?: 0
                        when {
                            !backup.canRead -> Text(
                                "HomeDrive isn't allowed to see your photos anymore.",
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            running != null && total > 0 -> {
                                Text("Backing up: $done of $total", style = MaterialTheme.typography.bodyMedium)
                                LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
                            }
                            running != null -> {
                                Text("Checking for new photos…", style = MaterialTheme.typography.bodyMedium)
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            }
                            backup.error != null -> Text(
                                backup.error!!,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            else -> Text(
                                when {
                                    backup.count == 0 && backup.last == 0L -> "Waiting for photos to back up"
                                    else -> (if (backup.count == 1) "1 photo backed up" else "${backup.count} photos backed up") +
                                        (if (backup.last > 0) " · last " + whenText(backup.last / 1000.0) else "")
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.testTag("backup-status"),
                            )
                        }
                        if (backup.partial) {
                            Text(
                                "HomeDrive can only see the photos you picked. To back up all your photos, allow access to all of them.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(onClick = { askPhotos.launch(photoPermissions()) }) { Text("Allow all photos") }
                        } else if (!backup.canRead) {
                            OutlinedButton(onClick = { askPhotos.launch(photoPermissions()) }) { Text("Allow") }
                        }
                        if (backup.canRead) {
                            OutlinedButton(
                                onClick = {
                                    session.backupError = null
                                    PhotoBackup.runNow(context)
                                    scope.launch { snackbar.showSnackbar("Backing up now") }
                                },
                                enabled = running == null,
                                modifier = Modifier.testTag("backup-now"),
                            ) { Text("Back up now") }
                        }
                        if (backup.wifiOnly) {
                            Text(
                                "Backs up when this phone is on Wi-Fi and the battery isn't low.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // ---------------------------------------------------------------- app
            item {
                HorizontalDivider(modifier = Modifier.padding(top = 12.dp))
                SectionTitle("App")
                val u = update
                ListItem(
                    modifier = Modifier.clickable {
                        if (u != null) {
                            if (!openUrl(context, u.url)) scope.launch { snackbar.showSnackbar("No web browser on this phone.") }
                        } else {
                            checkForUpdate(quiet = false)
                        }
                    }.testTag("update"),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.Filled.SystemUpdate, contentDescription = null) },
                    headlineContent = { Text(if (u != null) "Update to version ${u.version}" else "Check for updates") },
                    supportingContent = {
                        Text(
                            if (u != null) {
                                "Downloads the new version. Open it to install (your files and settings stay)."
                            } else {
                                "Version ${BuildConfig.VERSION_NAME}"
                            },
                        )
                    },
                    trailingContent = { if (checkingUpdate) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
                )
                ListItem(
                    modifier = Modifier.clickable(enabled = !signingOut) { confirmSignOut = true }.testTag("signout"),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                    headlineContent = { Text("Sign out", color = MaterialTheme.colorScheme.error) },
                    supportingContent = { Text("Removes this phone from your HomeDrive") },
                    trailingContent = { if (signingOut) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
                )
            }
        }
    }

    if (chooseStart) {
        AlertDialog(
            onDismissRequest = { chooseStart = false },
            title = { Text("Back up the photos already on this phone?") },
            text = {
                Text(
                    "“All photos” copies everything in your camera roll now (this can take a while the first time). " +
                        "“Only new ones” starts with the next photo you take.",
                )
            },
            confirmButton = {
                TextButton(onClick = { chooseStart = false; startBackup(all = true) }, modifier = Modifier.testTag("backup-all")) {
                    Text("All photos")
                }
            },
            dismissButton = {
                TextButton(onClick = { chooseStart = false; startBackup(all = false) }, modifier = Modifier.testTag("backup-new")) {
                    Text("Only new ones")
                }
            },
        )
    }
    pairCode?.let { code ->
        val minutes = ((code.expires - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(1)
        AlertDialog(
            onDismissRequest = { pairCode = null },
            title = { Text("Pairing code") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        code.code.chunked(3).joinToString(" "),
                        style = MaterialTheme.typography.displaySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.testTag("pair-code"),
                    )
                    Text(
                        "On the new device, sign in as ${session.username} and type this code when it asks. " +
                            "It works once, for the next $minutes minutes.",
                    )
                }
            },
            confirmButton = { TextButton(onClick = { pairCode = null }) { Text("Done") } },
        )
    }
    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text("Sign out of HomeDrive?") },
            text = {
                Text(
                    "This phone is removed from your HomeDrive and photo backup stops. Your files stay on your HomeDrive. " +
                        "To sign in on this phone again, you'll need a new pairing code.",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmSignOut = false
                        signingOut = true
                        scope.launch { signOutHere(context) }
                    },
                    modifier = Modifier.testTag("confirm-signout"),
                ) { Text("Sign out", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
        )
    }
}

/** HomeDrive's Trash: put things back. (Emptying it is done on the computer or in the browser.) */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrashScreen(onBack: () -> Unit, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)
    val state by produceState<Loaded<Pair<List<TrashItem>, Int>>>(Loaded.Loading, reloadKey) {
        val result: Loaded<Pair<List<TrashItem>, Int>> = try {
            val items = homedrive(context) { it.trash() }
            val days = try {
                homedrive(context) { it.me().cleanupDays }
            } catch (e: Exception) {
                -1
            }
            Loaded.Ready(items to days)
        } catch (e: Exception) {
            Loaded.Failed(friendlyError(e))
        }
        value = result
        refreshing = false
    }
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                title = { Text("Trash", fontWeight = FontWeight.SemiBold) },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; reloadKey++ },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            when (val s = state) {
                is Loaded.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is Loaded.Failed -> LazyColumn(Modifier.fillMaxSize()) { item { EmptyState(Icons.Filled.Delete, "Couldn't open the trash", s.message) } }
                is Loaded.Ready -> {
                    val (items, days) = s.data
                    LazyColumn(Modifier.fillMaxSize().testTag("trash-list"), contentPadding = PaddingValues(bottom = 24.dp)) {
                        item {
                            Text(
                                when {
                                    days > 0 -> "Things you delete stay here for $days days, then they're deleted for good."
                                    days == 0 -> "Things you delete stay here until the trash is emptied on your computer or in the browser."
                                    else -> "Things you delete stay here for a while before they're deleted for good."
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                        if (items.isEmpty()) item { EmptyState(Icons.Filled.Delete, "The trash is empty", "Nothing to put back.") }
                        items(items.distinctBy { it.trashName }, key = { it.trashName }) { t ->
                            val name = t.original.substringAfterLast('/').ifEmpty { t.entry.name }
                            val shown = t.entry.copy(name = name)
                            ListItem(
                                modifier = Modifier.testTag("trash:$name"),
                                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                leadingContent = { EntryIcon(shown, thumb = false) },
                                headlineContent = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                supportingContent = {
                                    Text(
                                        "From " + parentOf(t.original).ifEmpty { "My files" } + " · deleted " + whenText(t.deleted),
                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                trailingContent = {
                                    if (restoring == t.trashName) {
                                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                    } else {
                                        TextButton(
                                            onClick = {
                                                restoring = t.trashName
                                                scope.launch {
                                                    try {
                                                        val back = homedrive(context) { it.restore(t.trashName) }
                                                        snackbar.showSnackbar("Put back in " + parentOf(back.path).ifEmpty { "My files" })
                                                        reloadKey++
                                                    } catch (e: Exception) {
                                                        snackbar.showSnackbar(friendlyError(e))
                                                    } finally {
                                                        restoring = null
                                                    }
                                                }
                                            },
                                            enabled = restoring == null,
                                        ) {
                                            Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.size(6.dp))
                                            Text("Put back")
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

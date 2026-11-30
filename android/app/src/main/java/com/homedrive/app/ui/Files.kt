package com.homedrive.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.homedrive.app.OpenFiles
import com.homedrive.app.Thumbs
import com.homedrive.app.Uploads
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.Entry
import com.homedrive.app.core.formatSize
import com.homedrive.app.core.friendlyError
import com.homedrive.app.session
import com.homedrive.app.summarize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What a list screen shows while loading, when loaded, or when it failed. */
sealed interface Loaded<out T> {
    data object Loading : Loaded<Nothing>
    data class Ready<T>(val data: T) : Loaded<T>
    data class Failed(val message: String) : Loaded<Nothing>
}

fun parentOf(path: String): String = if (path.contains('/')) path.substringBeforeLast('/') else ""

fun join(folder: String, name: String): String = if (folder.isEmpty()) name else "$folder/$name"

fun whenText(seconds: Double): String {
    if (seconds <= 0) return ""
    val t = Instant.ofEpochMilli((seconds * 1000).toLong()).atZone(ZoneId.systemDefault())
    val today = LocalDate.now()
    return when {
        t.toLocalDate() == today -> t.format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT))
        t.year == today.year -> t.format(DateTimeFormatter.ofPattern("MMM d"))
        else -> t.format(DateTimeFormatter.ofPattern("MMM d, yyyy"))
    }
}

fun iconFor(e: Entry): ImageVector {
    val mime = e.mime ?: ""
    val n = e.name.lowercase()
    return when {
        e.isDir -> Icons.Filled.Folder
        mime.startsWith("image/") -> Icons.Filled.Image
        mime.startsWith("video/") -> Icons.Filled.Movie
        mime.startsWith("audio/") -> Icons.Filled.MusicNote
        mime == "application/pdf" -> Icons.Filled.PictureAsPdf
        listOf(".zip", ".7z", ".rar", ".tar", ".gz", ".tgz").any { n.endsWith(it) } -> Icons.Filled.Archive
        else -> Icons.Filled.Description
    }
}

/** Runs a HomeDrive call off the main thread. A sign-in that stopped working sends you to the sign-in screen. */
suspend fun <T> CoroutineScope.homedrive(context: android.content.Context, block: (com.homedrive.app.core.Api) -> T): T {
    val session = context.session
    return withContext(Dispatchers.IO) {
        try {
            block(session.api())
        } catch (e: ApiException) {
            session.reportAuthProblem(e)
            throw e
        }
    }
}

@Composable
fun EntryIcon(e: Entry, size: Int = 40, thumb: Boolean = true) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.dp.roundToPx() }
    val thumbSize = if (px <= 128) 128 else 256
    val wantThumb = thumb && Thumbs.canHave(e)
    val bitmap by produceState(initialValue = if (wantThumb) Thumbs.cached(e, thumbSize) else null, e.path, e.modified, wantThumb) {
        val shown = value
        val loaded = when {
            !wantThumb -> null
            shown != null -> shown
            else -> try {
                Thumbs.load(context, context.session.api(), e, thumbSize)
            } catch (ex: Exception) {
                null
            }
        }
        value = loaded
    }
    Box(
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (e.isDir) Color.Transparent else MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center,
    ) {
        val b = bitmap
        if (b != null) {
            Image(b.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(
                iconFor(e), contentDescription = null,
                tint = if (e.isDir) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size((size * 0.62).dp),
            )
        }
    }
}

@Composable
fun EntryRow(e: Entry, showFolder: Boolean, onClick: () -> Unit, onMore: () -> Unit) {
    val sub = when {
        showFolder -> parentOf(e.path).ifEmpty { "My files" }
        e.isDir -> "Folder"
        else -> listOf(formatSize(e.size), whenText(e.modified)).filter { it.isNotEmpty() }.joinToString(" · ")
    }
    ListItem(
        modifier = Modifier.clickable(onClick = onClick).testTag("entry:" + e.name),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = { EntryIcon(e) },
        headlineContent = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text(sub, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (e.starred) {
                    Icon(Icons.Filled.Star, contentDescription = "Starred", tint = Color(0xFFE8A400), modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onMore) { Icon(Icons.Filled.MoreVert, contentDescription = "More for ${e.name}") }
            }
        },
    )
}

@Composable
fun EmptyState(icon: ImageVector, title: String, text: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 72.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Everything you can do to a file or folder: open, save, share, star, rename, delete. */
class EntryActions(
    private val context: android.content.Context,
    private val scope: CoroutineScope,
    private val snackbar: SnackbarHostState,
    private val reload: () -> Unit,
) {
    var sheetFor by mutableStateOf<Entry?>(null)
    var renaming by mutableStateOf<Entry?>(null)
    var deleting by mutableStateOf<Entry?>(null)
    var sharing by mutableStateOf<Entry?>(null)
    var shareUrl by mutableStateOf<String?>(null)
    var progressTitle by mutableStateOf<String?>(null)
    var progress by mutableFloatStateOf(0f)
    var saving: Entry? = null
    private var job: Job? = null

    fun message(text: String) {
        scope.launch { snackbar.showSnackbar(text) }
    }

    fun open(e: Entry) {
        progressTitle = "Opening “${e.name}”"
        progress = 0f
        job = scope.launch {
            try {
                // Cancel stops the download itself, not just the waiting.
                val file = homedrive(context) { api -> OpenFiles.download(context, api, e) { p -> ensureActive(); progress = p } }
                progressTitle = null
                try {
                    context.startActivity(OpenFiles.viewIntent(context, file, e.mime))
                } catch (ex: ActivityNotFoundException) {
                    message("No app on this phone can open this kind of file. Try “Save to phone”.")
                }
            } catch (ex: Exception) {
                progressTitle = null
                if (ex !is kotlinx.coroutines.CancellationException) message(friendlyError(ex))
            }
        }
    }

    fun cancel() {
        job?.cancel()
        progressTitle = null
    }

    fun saveTo(e: Entry, target: Uri) {
        progressTitle = "Saving “${e.name}”"
        progress = 0f
        job = scope.launch {
            try {
                homedrive(context) { api -> OpenFiles.saveTo(context, api, e, target) { p -> ensureActive(); progress = p } }
                progressTitle = null
                message("Saved to your phone")
            } catch (ex: Exception) {
                progressTitle = null
                if (ex !is kotlinx.coroutines.CancellationException) message(friendlyError(ex))
            }
        }
    }

    fun star(e: Entry) = scope.launch {
        try {
            homedrive(context) { it.star(e.path, !e.starred) }
            reload()
        } catch (ex: Exception) {
            message(friendlyError(ex))
        }
    }

    fun rename(e: Entry, newName: String) = scope.launch {
        val n = newName.trim()
        if (n.isEmpty() || n == e.name) return@launch
        if (n.contains('/')) {
            message("Names can't contain /")
            return@launch
        }
        try {
            homedrive(context) { it.move(e.path, join(parentOf(e.path), n)) }
            reload()
        } catch (ex: Exception) {
            message(if (ex is ApiException && ex.status == 409) "Something with that name is already there." else friendlyError(ex))
        }
    }

    fun delete(e: Entry) = scope.launch {
        try {
            homedrive(context) { it.delete(e.path) }
            message("Moved to HomeDrive's Trash")
            reload()
        } catch (ex: Exception) {
            message(friendlyError(ex))
        }
    }

    fun share(e: Entry, days: Int?, password: String) = scope.launch {
        try {
            val s = homedrive(context) { it.createShare(e.path, days, password.ifEmpty { null }) }
            if (s.url == null) {
                message("Link made, but share links only work once your HomeDrive is reachable from anywhere (turn that on on its computer).")
            } else {
                shareUrl = s.url
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s.url)
                context.startActivity(Intent.createChooser(send, "Share link to “${e.name}”").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch (ex: Exception) {
            message(friendlyError(ex))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EntryActionUi(actions: EntryActions) {
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val e = actions.saving
        if (uri != null && e != null) actions.saveTo(e, uri)
    }
    actions.sheetFor?.let { e ->
        ModalBottomSheet(onDismissRequest = { actions.sheetFor = null }, sheetState = rememberModalBottomSheetState()) {
            Row(modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                EntryIcon(e, 44)
                Spacer(Modifier.size(14.dp))
                Column {
                    Text(e.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        if (e.isDir) "Folder" else formatSize(e.size),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            @Composable
            fun ActionRow(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
                ListItem(
                    modifier = Modifier.clickable {
                        actions.sheetFor = null
                        onClick()
                    }.testTag(tag),
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    leadingContent = { Icon(icon, contentDescription = null) },
                    headlineContent = { Text(label) },
                )
            }
            if (!e.isDir) {
                ActionRow(Icons.AutoMirrored.Filled.OpenInNew, "Open", "action-open") { actions.open(e) }
                ActionRow(Icons.Filled.Download, "Save to phone", "action-save") {
                    actions.saving = e
                    saveLauncher.launch(e.name)
                }
            }
            ActionRow(Icons.Filled.Link, "Share link…", "action-share") { actions.sharing = e }
            ActionRow(if (e.starred) Icons.Filled.StarBorder else Icons.Filled.Star, if (e.starred) "Remove star" else "Star", "action-star") {
                actions.star(e)
            }
            ActionRow(Icons.Filled.Edit, "Rename…", "action-rename") { actions.renaming = e }
            ActionRow(Icons.Filled.Delete, "Move to trash", "action-delete") { actions.deleting = e }
            Spacer(Modifier.height(24.dp))
        }
    }
    actions.renaming?.let { e ->
        TextDialog(
            title = "Rename", initial = e.name, confirm = "Rename",
            selectUntil = if (e.isDir || !e.name.contains('.')) e.name.length else e.name.lastIndexOf('.'),
            onDone = { actions.renaming = null; if (it != null) actions.rename(e, it) },
        )
    }
    actions.deleting?.let { e ->
        AlertDialog(
            onDismissRequest = { actions.deleting = null },
            title = { Text("Move to trash?") },
            text = { Text("“${e.name}” goes to HomeDrive's Trash. You can put it back from there (Settings → Trash).") },
            confirmButton = {
                TextButton(onClick = { actions.deleting = null; actions.delete(e) }, modifier = Modifier.testTag("confirm-delete")) {
                    Text("Move to trash")
                }
            },
            dismissButton = { TextButton(onClick = { actions.deleting = null }) { Text("Cancel") } },
        )
    }
    actions.sharing?.let { e -> ShareDialog(e, onDone = { days, pw -> actions.sharing = null; if (days != null) actions.share(e, days.takeIf { it > 0 }, pw) }) }
    actions.progressTitle?.let { title ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = { LinearProgressIndicator(progress = { actions.progress }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { actions.cancel() }) { Text("Cancel") } },
        )
    }
}

@Composable
fun TextDialog(title: String, initial: String, confirm: String, selectUntil: Int = initial.length, onDone: (String?) -> Unit) {
    var value by remember {
        mutableStateOf(
            androidx.compose.ui.text.input.TextFieldValue(
                initial, selection = androidx.compose.ui.text.TextRange(0, selectUntil.coerceIn(0, initial.length)),
            ),
        )
    }
    val focus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone(value.text) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("dialog-text"),
            )
            LaunchedEffect(Unit) { requestFocusSafely(focus) }
        },
        confirmButton = { TextButton(onClick = { onDone(value.text) }, modifier = Modifier.testTag("dialog-ok")) { Text(confirm) } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}

/** Puts the keyboard in a field once it's on screen (never crashes if it isn't yet). */
suspend fun requestFocusSafely(focus: FocusRequester) {
    repeat(10) {
        try {
            focus.requestFocus()
            return
        } catch (e: IllegalStateException) {
            delay(50)
        }
    }
}

@Composable
fun ShareDialog(e: Entry, onDone: (Int?, String) -> Unit) {
    var days by remember { mutableIntStateOf(7) }
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { onDone(null, "") },
        title = { Text("Share “${e.name}”", maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Anyone with the link can " + if (e.isDir) "see and download this folder." else "download this file.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text("Link stops working", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((d, label) in listOf(1 to "1 day", 7 to "7 days", 30 to "30 days", 0 to "Never")) {
                        FilterChip(selected = days == d, onClick = { days = d }, label = { Text(label) })
                    }
                }
                OutlinedTextField(
                    value = password, onValueChange = { password = it }, singleLine = true,
                    label = { Text("Password (optional)") }, modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDone(days, password) }, modifier = Modifier.testTag("share-ok")) { Text("Create link") } },
        dismissButton = { TextButton(onClick = { onDone(null, "") }) { Text("Cancel") } },
    )
}

/** Browse your files: folders, search, upload, new folder. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FilesTab(path: String, onPath: (String) -> Unit, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var submitted by rememberSaveable { mutableStateOf("") }
    var newFolder by remember { mutableStateOf(false) }
    var addSheet by remember { mutableStateOf(false) }
    val actions = remember { EntryActions(context, scope, snackbar) { reloadKey++ } }

    // What's shown is for one folder (or search); pulling to refresh keeps it on screen while it reloads.
    val listKey = path + "\u0000" + submitted
    val loaded by produceState<Pair<String, Loaded<List<Entry>>>>(listKey to Loaded.Loading, listKey, reloadKey) {
        val key = listKey
        if (value.first != key) value = key to Loaded.Loading
        val result: Loaded<List<Entry>> = try {
            Loaded.Ready(
                if (submitted.isNotEmpty()) homedrive(context) { it.search(submitted) } else homedrive(context) { it.list(path) },
            )
        } catch (e: Exception) {
            Loaded.Failed(friendlyError(e))
        }
        value = key to result
        refreshing = false
    }
    val state = loaded.second

    // Upload progress, and refresh when an upload into this folder finishes.
    val uploadsFlow = remember { WorkManager.getInstance(context).getWorkInfosByTagFlow(Uploads.TAG) }
    val infos by uploadsFlow.collectAsStateWithLifecycle(emptyList())
    val uploads = summarize(infos)
    val finishedHere = infos.count { it.state == WorkInfo.State.SUCCEEDED && it.tags.contains("folder:$path") }
    LaunchedEffect(finishedHere) { if (finishedHere > 0) reloadKey++ }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            var queued = 0
            for (u in uris) {
                try {
                    val item = withContext(Dispatchers.IO) {
                        val described = Uploads.describe(context, u)
                        if (Uploads.keepAccess(context, u)) described else Uploads.copyForUpload(context, described)
                    }
                    Uploads.enqueue(context, item, path)
                    queued++
                } catch (e: Exception) {
                    snackbar.showSnackbar(friendlyError(e))
                }
            }
            if (queued > 0) snackbar.showSnackbar(if (queued == 1) "Uploading 1 file" else "Uploading $queued files")
        }
    }

    // The first upload asks (once) to show its progress in notifications.
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pick.launch(arrayOf("*/*")) }
    fun startPick() {
        val session = context.session
        if (Build.VERSION.SDK_INT >= 33 && !session.askedNotifications &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            session.askedNotifications = true
            askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            pick.launch(arrayOf("*/*"))
        }
    }

    BackHandler(enabled = searching || path.isNotEmpty()) {
        when {
            searching -> {
                searching = false
                query = ""
                submitted = ""
            }
            else -> onPath(parentOf(path))
        }
    }

    Scaffold(
        topBar = {
            if (searching) {
                val focus = remember { FocusRequester() }
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { searching = false; query = ""; submitted = "" }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close search")
                        }
                    },
                    title = {
                        TextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text("Search your files") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { submitted = query.trim() }),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
                            ),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("search-field"),
                        )
                    },
                    actions = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = ""; submitted = "" }) { Icon(Icons.Filled.Close, contentDescription = "Clear") }
                        }
                    },
                )
                LaunchedEffect(Unit) { requestFocusSafely(focus) }
            } else {
                TopAppBar(
                    navigationIcon = {
                        if (path.isNotEmpty()) {
                            IconButton(onClick = { onPath(parentOf(path)) }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                            }
                        }
                    },
                    title = {
                        Text(
                            if (path.isEmpty()) "My files" else path.substringAfterLast('/'),
                            maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold,
                        )
                    },
                    actions = {
                        IconButton(onClick = { searching = true }, modifier = Modifier.testTag("search")) {
                            Icon(Icons.Filled.Search, contentDescription = "Search")
                        }
                    },
                )
            }
        },
        floatingActionButton = {
            if (!searching) {
                ExtendedFloatingActionButton(
                    onClick = { addSheet = true },
                    icon = { Icon(Icons.Filled.CloudUpload, contentDescription = null) },
                    text = { Text("Add") },
                    modifier = Modifier.testTag("add"),
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            if (uploads.active) {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                    val total = uploads.running + uploads.waiting
                    Text(
                        (if (total == 1) "Uploading 1 file" else "Uploading $total files") + (uploads.name?.let { " · $it" } ?: ""),
                        style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(4.dp))
                    if (uploads.size > 0) {
                        LinearProgressIndicator(progress = { uploads.sent.toFloat() / uploads.size }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = { refreshing = true; reloadKey++ },
                modifier = Modifier.fillMaxSize(),
            ) {
                when (val s = state) {
                    is Loaded.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    is Loaded.Failed -> LazyColumn(Modifier.fillMaxSize()) {
                        item { EmptyState(Icons.Filled.Folder, "Couldn't open this", s.message) }
                    }
                    is Loaded.Ready -> LazyColumn(Modifier.fillMaxSize().testTag("list"), contentPadding = PaddingValues(bottom = 96.dp)) {
                        if (s.data.isEmpty()) {
                            item {
                                if (submitted.isNotEmpty()) {
                                    EmptyState(Icons.Filled.Search, "No matches", "Try a different name.")
                                } else {
                                    EmptyState(Icons.Filled.Folder, "This folder is empty", "Tap Add to upload files from your phone.")
                                }
                            }
                        }
                        items(s.data.distinctBy { it.path }, key = { it.path }) { e ->
                            EntryRow(
                                e, showFolder = submitted.isNotEmpty(),
                                onClick = {
                                    if (e.isDir) {
                                        searching = false
                                        submitted = ""
                                        query = ""
                                        onPath(e.path)
                                    } else {
                                        actions.open(e)
                                    }
                                },
                                onMore = { actions.sheetFor = e },
                            )
                        }
                    }
                }
            }
        }
    }

    if (addSheet) {
        ModalBottomSheet(onDismissRequest = { addSheet = false }, sheetState = rememberModalBottomSheetState()) {
            ListItem(
                modifier = Modifier.clickable { addSheet = false; startPick() }.testTag("add-upload"),
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = { Icon(Icons.Filled.CloudUpload, contentDescription = null) },
                headlineContent = { Text("Upload files") },
                supportingContent = { Text("From your phone, into this folder") },
            )
            ListItem(
                modifier = Modifier.clickable { addSheet = false; newFolder = true }.testTag("add-folder"),
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = { Icon(Icons.Filled.CreateNewFolder, contentDescription = null) },
                headlineContent = { Text("New folder") },
            )
            Spacer(Modifier.height(24.dp))
        }
    }
    if (newFolder) {
        TextDialog(title = "New folder", initial = "Untitled folder", confirm = "Create") { name ->
            newFolder = false
            val n = name?.trim()
            if (!n.isNullOrEmpty()) {
                scope.launch {
                    try {
                        homedrive(context) { it.mkdir(join(path, n)) }
                        reloadKey++
                    } catch (e: Exception) {
                        snackbar.showSnackbar(
                            if (e is ApiException && e.status == 409) "Something with that name is already there." else friendlyError(e),
                        )
                    }
                }
            }
        }
    }
    EntryActionUi(actions)
}

/** Recent or starred files: one list, no folders to walk through. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ListTab(title: String, starred: Boolean, snackbar: SnackbarHostState, onOpenFolder: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    val actions = remember { EntryActions(context, scope, snackbar) { reloadKey++ } }
    val state by produceState<Loaded<List<Entry>>>(Loaded.Loading, reloadKey) {
        val result: Loaded<List<Entry>> = try {
            Loaded.Ready(if (starred) homedrive(context) { it.starred() } else homedrive(context) { it.recent() })
        } catch (e: Exception) {
            Loaded.Failed(friendlyError(e))
        }
        value = result
        refreshing = false
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text(title, fontWeight = FontWeight.SemiBold) }) },
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = { refreshing = true; reloadKey++ },
            modifier = Modifier.padding(padding).fillMaxSize(),
        ) {
            when (val s = state) {
                is Loaded.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is Loaded.Failed -> LazyColumn(Modifier.fillMaxSize()) { item { EmptyState(Icons.Filled.Folder, "Couldn't load this", s.message) } }
                is Loaded.Ready -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (s.data.isEmpty()) {
                        item {
                            if (starred) {
                                EmptyState(Icons.Filled.StarBorder, "Nothing starred yet", "Star files and folders to find them quickly here.")
                            } else {
                                EmptyState(Icons.Filled.Description, "No recent files", "Files you add or change show up here.")
                            }
                        }
                    }
                    items(s.data.distinctBy { it.path }, key = { it.path }) { e ->
                        EntryRow(
                            e, showFolder = true,
                            onClick = { if (e.isDir) onOpenFolder(e.path) else actions.open(e) },
                            onMore = { actions.sheetFor = e },
                        )
                    }
                }
            }
        }
    }
    EntryActionUi(actions)
}

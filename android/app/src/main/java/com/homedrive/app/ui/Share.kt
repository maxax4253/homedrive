package com.homedrive.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.Button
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
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.homedrive.app.Shared
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.Entry
import com.homedrive.app.core.friendlyError
import com.homedrive.app.session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Pick the folder for what another app shared, then upload it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareScreen(shared: Shared, onOpenApp: () -> Unit, onDone: (Int) -> Unit) {
    val context = LocalContext.current
    val session = context.session
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    if (!session.signedIn || shared.count == 0) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.fillMaxSize().padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    if (shared.count == 0) "There's nothing here HomeDrive can save." else "Sign in to HomeDrive first",
                    style = MaterialTheme.typography.titleLarge,
                )
                Spacer(Modifier.height(8.dp))
                if (shared.count > 0) {
                    Text("Then share it to HomeDrive again.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = onOpenApp) { Text("Open HomeDrive") }
                }
                TextButton(onClick = { onDone(0) }) { Text("Close") }
            }
        }
        return
    }

    var path by rememberSaveable { mutableStateOf(session.shareFolder) }
    var reloadKey by remember { mutableIntStateOf(0) }
    var newFolder by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var prepared by remember { mutableIntStateOf(0) }

    val folders by produceState<Loaded<List<Entry>>>(Loaded.Loading, path, reloadKey) {
        value = Loaded.Loading
        val result: Loaded<List<Entry>> = try {
            Loaded.Ready(homedrive(context) { api -> api.list(path).filter { it.isDir } })
        } catch (e: Exception) {
            if (e is ApiException && e.status == 404 && path.isNotEmpty()) {
                path = "" // the folder from last time is gone
                Loaded.Loading
            } else {
                Loaded.Failed(friendlyError(e))
            }
        }
        value = result
    }

    BackHandler(enabled = path.isNotEmpty() && !saving) { path = parentOf(path) }

    fun save() {
        if (saving) return
        saving = true
        scope.launch {
            try {
                val n = withContext(Dispatchers.IO) { shared.saveTo(context, path) { i -> prepared = i } }
                session.shareFolder = path
                onDone(n)
            } catch (e: Exception) {
                saving = false
                snackbar.showSnackbar(friendlyError(e))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = { onDone(0) }, enabled = !saving) { Icon(Icons.Filled.Close, contentDescription = "Cancel") }
                },
                title = {
                    Column {
                        Text("Save to HomeDrive", fontWeight = FontWeight.SemiBold)
                        Text(
                            when {
                                shared.count > 1 -> "${shared.count} items"
                                shared.text != null -> "A note"
                                else -> "1 file"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        },
        bottomBar = {
            Column(Modifier.navigationBarsPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (saving) {
                    Text(
                        if (shared.uris.size > 1) "Getting ready… (${prepared + 1} of ${shared.uris.size})" else "Getting ready…",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { newFolder = true }, enabled = !saving, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.CreateNewFolder, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text("New folder")
                    }
                    Button(onClick = { save() }, enabled = !saving, modifier = Modifier.weight(1f).testTag("save-here")) {
                        Text("Save here")
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ListItem(
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                leadingContent = {
                    if (path.isNotEmpty()) {
                        IconButton(onClick = { path = parentOf(path) }, enabled = !saving) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Up one folder")
                        }
                    }
                },
                headlineContent = {
                    Text(
                        if (path.isEmpty()) "My files" else path.substringAfterLast('/'),
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = {
                    Text(if (path.isEmpty()) "Saving at the top of your files" else "My files/$path", maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
            )
            HorizontalDivider()
            when (val f = folders) {
                is Loaded.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                is Loaded.Failed -> EmptyState(Icons.Filled.Folder, "Couldn't open your HomeDrive", f.message)
                is Loaded.Ready -> LazyColumn(Modifier.fillMaxSize()) {
                    if (f.data.isEmpty()) {
                        item {
                            Text(
                                "No folders in here.",
                                modifier = Modifier.padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(f.data.distinctBy { it.path }, key = { it.path }) { e ->
                        ListItem(
                            modifier = Modifier.clickable(enabled = !saving) { path = e.path }.testTag("folder:" + e.name),
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            leadingContent = { Icon(Icons.Filled.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                            headlineContent = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }
        }
    }

    if (newFolder) {
        TextDialog(title = "New folder", initial = "Untitled folder", confirm = "Create") { name ->
            newFolder = false
            val n = name?.trim()
            if (!n.isNullOrEmpty()) {
                scope.launch {
                    try {
                        val made = homedrive(context) { it.mkdir(join(path, n)) }
                        path = made.path.ifEmpty { join(path, n) }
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
}

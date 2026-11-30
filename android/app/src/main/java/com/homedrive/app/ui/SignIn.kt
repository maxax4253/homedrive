package com.homedrive.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.homedrive.app.R
import com.homedrive.app.core.Address
import com.homedrive.app.core.AddressException
import com.homedrive.app.core.Api
import com.homedrive.app.core.ApiException
import com.homedrive.app.core.friendlyError
import com.homedrive.app.session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** This HomeDrive wants a pairing code from this phone. */
private class NeedCode : Exception()

/**
 * Sign in to a HomeDrive, like on any new device: address, name, password and
 * a one-time pairing code (only the first time, or after this phone was removed).
 */
@Composable
fun SignInScreen(onSignedIn: () -> Unit) {
    val context = LocalContext.current
    val session = context.session
    val problem by session.problem.collectAsState()
    var address by rememberSaveable { mutableStateOf(session.server.removePrefix("https://")) }
    var name by rememberSaveable { mutableStateOf(session.username) }
    // (Not saved with the screen's state: a password never leaves memory.)
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var needCode by rememberSaveable { mutableStateOf(!session.pairedWith(session.server, session.username) || session.server.isEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy) return
        error = null
        val digits = code.filter { it.isDigit() }
        val server = try {
            Address.clean(address)
        } catch (e: AddressException) {
            error = e.message
            return
        }
        val user = name.trim().lowercase()
        if (user.isEmpty() || password.isEmpty()) {
            error = "Type your name and password."
            return
        }
        val paired = session.pairedWith(server, user)
        if (needCode && digits.length != 6 && digits.isNotEmpty()) {
            error = "The pairing code has 6 digits."
            return
        }
        busy = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    val api = Api(server)
                    val health = api.health()
                    when {
                        // A HomeDrive that doesn't use pairing (only on a home network): the password is enough.
                        !health.pairing -> api.login(user, password)
                        // This phone is still paired: the password alone signs in.
                        paired && digits.isEmpty() -> {
                            api.deviceKey = session.deviceKey
                            val s = api.login(user, password)
                            api.token = s.token
                            api.me() // checks this phone still counts as paired
                            s
                        }
                        digits.length != 6 -> throw NeedCode()
                        else -> api.pair(digits, user, password, session.deviceName())
                    }
                }
                session.saveSignIn(server, result)
                password = ""
                code = ""
                onSignedIn()
            } catch (e: NeedCode) {
                needCode = true
                error = "Type the 6-digit pairing code."
            } catch (e: ApiException) {
                error = when {
                    e.needsPairing -> {
                        needCode = true
                        "This phone needs a new pairing code."
                    }
                    e.status == 401 && (e.message ?: "").contains("code", ignoreCase = true) -> {
                        needCode = true
                        e.message ?: "That pairing code isn't right, or it expired."
                    }
                    e.status == 401 -> "That name or password isn't right."
                    e.status == 403 || e.status == 429 -> e.message ?: "Not allowed."
                    e.status == 404 -> "That address doesn't look like a HomeDrive."
                    else -> friendlyError(e)
                }
            } catch (e: Exception) {
                error = friendlyError(e)
            } finally {
                busy = false
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 460.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Image(painterResource(R.drawable.logo), contentDescription = null, modifier = Modifier.size(104.dp))
                Text("HomeDrive", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Sign in to your HomeDrive",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                problem?.let {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
                        Text(it, modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = address,
                    onValueChange = { address = it.trim() },
                    label = { Text("Address") },
                    placeholder = { Text("homedrive.….ts.net") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth().testTag("address"),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth().testTag("name"),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = if (needCode) ImeAction.Next else ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                    modifier = Modifier.fillMaxWidth().testTag("password"),
                )
                if (needCode) {
                    OutlinedTextField(
                        value = code,
                        onValueChange = { v -> code = v.filter { it.isDigit() }.take(6) },
                        label = { Text("Pairing code") },
                        placeholder = { Text("123456") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        supportingText = {
                            Text(
                                "The first time, this phone needs a code. Get one on a device that's already signed in " +
                                    "(Settings → Devices → Add a device), or in HomeDrive on the computer it runs on.",
                            )
                        },
                        modifier = Modifier.fillMaxWidth().testTag("code"),
                    )
                }
                error?.let {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Text(
                            it,
                            modifier = Modifier.padding(14.dp).fillMaxWidth().testTag("error"),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                Button(
                    onClick = { submit() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().height(52.dp).testTag("signin"),
                ) {
                    if (busy) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    } else {
                        Text("Sign in", style = MaterialTheme.typography.titleMedium)
                    }
                }
                Text(
                    "HomeDrive keeps your files on your own computer at home.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

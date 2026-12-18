package com.mdreader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mdreader.data.AccountStore
import com.mdreader.data.comments.CommentsException
import com.mdreader.data.comments.CommentsRepository
import kotlinx.coroutines.launch

private data class AccountSource(
    val id: String,
    val name: String,
    val loginLabel: String,
    val hint: String,
    val discord: Boolean = false,
)

private val ACCOUNT_SOURCES = listOf(
    AccountSource(AccountStore.SOURCE_ASURA, "Asura Scans", "Email", "Your Asura email and password."),
    AccountSource(
        AccountStore.SOURCE_BATCAVE, "BatCave", "Username",
        "Your BatCave username and password.", discord = true,
    ),
    AccountSource(AccountStore.SOURCE_FWN, "Free Web Novel", "Email", "Your Free Web Novel email and password."),
)

/**
 * Where accounts are connected: one row per source, connected ones showing who is signed in,
 * the rest opening a quiet login form. Credentials go straight to each site's own login and
 * only the resulting session (tokens or cookies) is kept, encrypted, on this device.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountsSheet(
    repository: CommentsRepository,
    onDismiss: () -> Unit,
    onGoogleAuth: (sourceId: String, provider: OAuthProvider) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var tick by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RectangleShape,
        containerColor = scheme.surfaceContainer,
        scrimColor = scheme.scrim.copy(alpha = 0.32f),
        tonalElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = ScreenPad),
        ) {
            Row(
                modifier = Modifier.padding(vertical = 20.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    text = "Accounts",
                    style = MaterialTheme.typography.titleLarge,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Micro(text = "On-device only")
            }
            Hairline()

            ACCOUNT_SOURCES.forEach { source ->
                val account = remember(tick, source.id) { repository.account(source.id) }
                Column(modifier = Modifier.padding(vertical = 16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = source.name,
                                style = MaterialTheme.typography.titleMedium,
                                color = scheme.onSurface,
                            )
                            Spacer(Modifier.height(4.dp))
                            if (account != null) {
                                Micro(text = "Connected as ${account.username}", accent = true)
                            } else {
                                Micro(text = source.hint)
                            }
                        }
                        if (account != null) {
                            Micro(
                                text = "Disconnect",
                                modifier = Modifier
                                    .clickable {
                                        scope.launch {
                                            runCatching { repository.logout(source.id) }
                                            tick++
                                        }
                                    }
                                    .padding(8.dp)
                                    .semantics {
                                        contentDescription = "Disconnect ${source.name}"
                                        role = Role.Button
                                    },
                            )
                        } else {
                            Micro(
                                text = if (expanded == source.id) "Close" else "Connect",
                                accent = true,
                                modifier = Modifier
                                    .clickable { expanded = if (expanded == source.id) null else source.id }
                                    .padding(8.dp)
                                    .semantics {
                                        contentDescription = "Connect ${source.name}"
                                        role = Role.Button
                                    },
                            )
                        }
                    }
                    if (account == null && expanded == source.id) {
                        LoginForm(
                            source = source,
                            onGoogle = { onGoogleAuth(source.id, OAuthProvider.GOOGLE) },
                            onDiscord = if (source.discord) {
                                { onGoogleAuth(source.id, OAuthProvider.DISCORD) }
                            } else {
                                null
                            },
                            onLogin = { user, password ->
                                runCatching { repository.login(source.id, user, password) }
                                    .onSuccess {
                                        tick++
                                        expanded = null
                                    }
                                    .exceptionOrNull()
                                    ?.let { loginErrorMessage(it) }
                                    .orEmpty()
                            },
                        )
                    }
                }
                Hairline()
            }

            Spacer(Modifier.height(16.dp))
            Text(
                text = "Passwords are sent only to that site's own login, and just the " +
                    "resulting session is stored, encrypted, on this device.",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }
}

private fun loginErrorMessage(e: Throwable): String = when (e) {
    is CommentsException -> e.message ?: "Login failed."
    else -> e.message ?: "Login failed."
}

/** One source's login form: identifier, password, and the site's answer when it refuses. */
@Composable
private fun LoginForm(
    source: AccountSource,
    onGoogle: () -> Unit,
    onDiscord: (() -> Unit)?,
    onLogin: suspend (user: String, password: String) -> String,
) {
    val scheme = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    var user by remember(source.id) { mutableStateOf("") }
    var password by remember(source.id) { mutableStateOf("") }
    var busy by remember(source.id) { mutableStateOf(false) }
    var error by remember(source.id) { mutableStateOf("") }

    Column(modifier = Modifier.padding(top = 12.dp)) {
        AuthField(label = source.loginLabel, value = user, onValue = { user = it }, password = false)
        Spacer(Modifier.height(10.dp))
        AuthField(label = "Password", value = password, onValue = { password = it }, password = true)
        if (error.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                text = error,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.primary,
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = scheme.primary,
                    strokeWidth = 1.5.dp,
                )
                Spacer(Modifier.width(10.dp))
            }
            Micro(
                text = "Log in",
                accent = true,
                modifier = Modifier
                    .clickable(enabled = !busy) {
                        busy = true
                        error = ""
                        scope.launch {
                            val failure = runCatching { onLogin(user.trim(), password) }
                                .getOrElse { loginErrorMessage(it) }
                            error = failure
                            busy = false
                            if (failure.isEmpty()) keyboard?.hide()
                        }
                    }
                    .padding(8.dp)
                    .semantics {
                        contentDescription = "Log in to ${source.name}"
                        role = Role.Button
                    },
            )
        }
        Spacer(Modifier.height(6.dp))
        Micro(text = "Or continue with")
        Spacer(Modifier.height(4.dp))
        Micro(
            text = "Continue with Google",
            accent = true,
            modifier = Modifier
                .clickable(onClick = onGoogle)
                .padding(8.dp)
                .semantics {
                    contentDescription = "Continue with Google on ${source.name}"
                    role = Role.Button
                },
        )
        if (onDiscord != null) {
            Micro(
                text = "Continue with Discord",
                accent = true,
                modifier = Modifier
                    .clickable(onClick = onDiscord)
                    .padding(8.dp)
                    .semantics {
                        contentDescription = "Continue with Discord on ${source.name}"
                        role = Role.Button
                    },
            )
        }
    }
}

@Composable
private fun AuthField(label: String, value: String, onValue: (String) -> Unit, password: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Column {
        Micro(text = label)
        Spacer(Modifier.height(6.dp))
        BasicTextField(
            value = value,
            onValueChange = onValue,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = scheme.onSurface),
            cursorBrush = SolidColor(scheme.primary),
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { /* the Log in button submits */ }),
            modifier = Modifier
                .fillMaxWidth()
                .background(scheme.background)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            decorationBox = { field ->
                androidx.compose.foundation.layout.Box {
                    if (value.isEmpty()) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyLarge,
                            color = scheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                    field()
                }
            },
        )
        Spacer(Modifier.height(6.dp))
        Hairline(color = scheme.onSurface)
    }
}

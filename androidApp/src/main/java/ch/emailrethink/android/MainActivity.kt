package ch.emailrethink.android

import android.content.ClipData
import android.content.ClipboardManager
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Switch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ch.emailrethink.store.InboxEntry
import ch.emailrethink.classify.MailboxSection
import ch.emailrethink.classify.MailCategory
import ch.emailrethink.classify.MailClassification
import ch.emailrethink.classify.codeIsCurrent
import ch.emailrethink.classify.mailFacts
import ch.emailrethink.classify.demoAvailable
import ch.emailrethink.transport.providerPreset
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private val viewModel: MailViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            setRecentsScreenshotEnabled(false)
        }
        LiveMode.initialize(this)
        setContent {
            val palette = if (isSystemInDarkTheme()) darkColorScheme(
                primary = Color(0xFF80D4C5), surface = Color(0xFF172B37),
            ) else lightColorScheme(
                primary = Color(0xFF146B65), background = Color(0xFFF1F3F1),
                surface = Color(0xFFFCFDFB), onSurface = Color(0xFF172B37),
            )
            MaterialTheme(colorScheme = palette) {
                var section by rememberSaveable { mutableStateOf(MailboxSection.POLE.name) }
                var query by androidx.compose.runtime.remember { mutableStateOf("") }
                Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                    val screen by viewModel.screen.collectAsState()
                    val message = screen as? Screen.Message
                    val codeVisible = message != null && message.body != null &&
                        message.inbox.classifications[message.entry.id]?.extractedCode != null
                    androidx.compose.runtime.SideEffect {
                        if (codeVisible) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    }
                    val liveAccount = when (val current = screen) {
                        is Screen.Inbox -> current.account.id.takeUnless { current.demo }
                        is Screen.Message -> current.inbox.account.id.takeUnless { current.inbox.demo }
                        else -> null
                    }
                    androidx.compose.runtime.LaunchedEffect(liveAccount) {
                        liveAccount?.let { LiveMode.requestStart(this@MainActivity, it) }
                    }
                    NotificationPermissionRequest(enabled = (screen as? Screen.Inbox)?.demo == false)
                    when (val current = screen) {
                        Screen.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                        is Screen.Setup -> SetupScreen(
                            current,
                            onSubmit = {
                                section = MailboxSection.POLE.name
                                query = ""
                                viewModel.submitSetup(it)
                            },
                            onDemo = {
                                section = MailboxSection.POLE.name
                                query = ""
                                viewModel.openDemo()
                            },
                        )
                        is Screen.Inbox -> InboxScreen(
                            current,
                            section = MailboxSection.valueOf(section),
                            onSection = { section = it.name },
                            query = query,
                            onQuery = { query = it },
                            onRefresh = viewModel::refresh,
                            onOpen = viewModel::open,
                            onRemoveAccount = viewModel::removeAccount,
                            onReenterPassword = viewModel::reenterPassword,
                        )
                        is Screen.Message -> {
                            BackHandler(onBack = viewModel::closeMessage)
                            MessageScreen(current, onBack = viewModel::closeMessage)
                        }
                    }
                }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        val accountId = when (val current = viewModel.screen.value) {
            is Screen.Inbox -> current.account.id.takeUnless { current.demo }
            is Screen.Message -> current.inbox.account.id.takeUnless { current.inbox.demo }
            else -> null
        }
        accountId?.let { LiveMode.requestStart(this, it) }
    }

}

@Composable
fun SetupScreen(state: Screen.Setup, onSubmit: (SetupInput) -> Unit, onDemo: () -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("993") }
    var username by rememberSaveable { mutableStateOf("") }
    // Das Passwort wird bewusst nicht über Prozess-Neustarts hinweg aufbewahrt.
    var password by androidx.compose.runtime.remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("email rethink", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        Text("Konto einrichten", style = MaterialTheme.typography.headlineMedium)
        Text(
            "IMAP-Zugang deines Mailanbieters. Die Verbindung ist immer TLS-verschlüsselt; " +
                "das Passwort wird nur auf diesem Gerät im Android Keystore geschützt gespeichert.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = email,
            onValueChange = { value ->
                // Fill in known providers, but never overwrite a server the person typed.
                val before = providerPreset(email)
                val after = providerPreset(value)
                if (after != null && (host.isBlank() || host == before?.host)) {
                    host = after.host
                    port = after.port.toString()
                } else if (after == null && before != null && host == before.host) {
                    host = ""
                }
                email = value
            },
            label = { Text("E-Mail-Adresse") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = host, onValueChange = { host = it }, label = { Text("IMAP-Server (z. B. imap.example.org)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        OutlinedTextField(
            value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, label = { Text("Port (TLS, meist 993)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        OutlinedTextField(
            value = username, onValueChange = { username = it }, label = { Text("Benutzername (leer = E-Mail-Adresse)") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it }, label = { Text("Passwort oder App-Passwort") },
            singleLine = true, modifier = Modifier.fillMaxWidth(), enabled = !state.busy,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        )
        providerPreset(email)?.let { preset ->
            Text(preset.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        state.error?.let { ErrorText(it) }
        Button(
            onClick = { onSubmit(SetupInput(email, host, port, username, password)) },
            enabled = !state.busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (state.busy) "Verbinde …" else "Verbinden")
        }
        if (demoAvailable) {
            TextButton(onClick = onDemo, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) {
                Text("Demo mit Beispielmails öffnen")
            }
        }
    }
}

@Composable
private fun LiveSettingsDialog(accountId: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val live by LiveMode.state.collectAsState()
    val enabled = live.accountId == accountId
    var permissionDenied by androidx.compose.runtime.remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionDenied = !granted
        if (granted) LiveMode.enable(context, accountId)
    }
    fun enable() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            permissionDenied = false
            LiveMode.enable(context, accountId)
        }
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Live-Modus") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Neue Mails sofort empfangen", modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { checked ->
                        if (checked) enable() else LiveMode.disable(context, accountId)
                    })
                }
                Text("Hält eine direkte IMAP-Verbindung mit einer ruhigen dauerhaften Benachrichtigung. Der normale Sync bleibt aktiv.")
                Text(if (enabled) live.phase.label else LivePhase.Off.label,
                    color = MaterialTheme.colorScheme.primary)
                if (enabled) live.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                if (permissionDenied) Text("Bitte Benachrichtigungen in den App-Einstellungen erlauben.", style = MaterialTheme.typography.bodySmall)
                if (enabled && (live.phase.terminal || live.phase == LivePhase.WaitingForApp)) {
                    TextButton(onClick = { enable() }) { Text("Erneut versuchen") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Schliessen") } },
    )
}

private val pendingClassification = MailClassification(MailCategory.IMPORTANT, "Noch nicht analysiert", onPole = false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(
    state: Screen.Inbox,
    section: MailboxSection,
    onSection: (MailboxSection) -> Unit,
    query: String,
    onQuery: (String) -> Unit,
    onRefresh: () -> Unit,
    onOpen: (InboxEntry) -> Unit,
    onRemoveAccount: () -> Unit,
    onReenterPassword: (String) -> Unit,
) {
    val entries = state.entries.filter { entry ->
        section.includes(state.classifications[entry.id] ?: pendingClassification) &&
            (query.isBlank() || listOf(entry.subject, entry.senderName, entry.senderAddress)
                .any { it?.contains(query.trim(), ignoreCase = true) == true })
    }
    var passwordDialog by androidx.compose.runtime.remember { mutableStateOf(false) }
    var confirmRemove by rememberSaveable { mutableStateOf(false) }
    var liveSettings by rememberSaveable { mutableStateOf(false) }
    val live by LiveMode.state.collectAsState()
    if (liveSettings && !state.demo) {
        LiveSettingsDialog(state.account.id, onDismiss = { liveSettings = false })
    }
    if (passwordDialog) {
        var password by androidx.compose.runtime.remember { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { passwordDialog = false },
            title = { Text("Passwort neu eingeben") },
            text = { OutlinedTextField(password, { password = it }, visualTransformation = PasswordVisualTransformation(), singleLine = true) },
            confirmButton = { TextButton(enabled = password.isNotEmpty(), onClick = {
                onReenterPassword(password)
                password = ""
                passwordDialog = false
            }) { Text("Speichern") } },
            dismissButton = { TextButton(onClick = { passwordDialog = false }) { Text("Abbrechen") } },
        )
    }
    if (confirmRemove) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Konto entfernen?") },
            text = { Text("Die lokal gespeicherten Maildaten und Zugangsdaten dieses Kontos werden entfernt.") },
            confirmButton = { TextButton(onClick = { confirmRemove = false; onRemoveAccount() }) { Text("Entfernen") } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("Abbrechen") } },
        )
    }
    Column(Modifier.fillMaxSize()) {
        if (state.credentialsInvalid) {
            ErrorText("Zugangsdaten ungültig")
            TextButton(onClick = { passwordDialog = true }) { Text("Passwort neu eingeben") }
        }

        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("email rethink", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                Text(state.account.email, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!state.demo && live.accountId == state.account.id) {
                    Text(live.phase.label, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (!state.demo) {
                TextButton(onClick = { liveSettings = true }) { Text("Live") }
            }
            TextButton(
                onClick = { if (state.demo) onRemoveAccount() else confirmRemove = true },
                enabled = !state.refreshing,
            ) { Text(if (state.demo) "Demo verlassen" else "Konto") }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            MailboxSection.entries.forEach { destination ->
                val count = state.entries.count { destination.includes(state.classifications[it.id] ?: pendingClassification) }
                FilterChip(
                    selected = destination == section,
                    onClick = { onSection(destination) },
                    label = { Text("${destination.title} · $count") },
                )
            }
        }
        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(section.title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
                if (!state.demo) TextButton(onClick = onRefresh, enabled = !state.refreshing) { Text("Aktualisieren") }
            }
            Text(
                if (state.demo) "Beispieldaten · offline" else "Kategorien aus Betreff und geladenem Inhalt",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                query, onQuery, label = { Text("Nachrichten suchen") }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
        }
        state.error?.let {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                ErrorText(it)
                if (state.entries.isNotEmpty()) {
                    Text("Angezeigt wird der zuletzt gespeicherte Stand.", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            LazyColumn(
                Modifier.fillMaxSize().padding(horizontal = 20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entries.isEmpty() && !state.refreshing) {
                    item { Text("Keine passenden Nachrichten.", Modifier.padding(vertical = 20.dp)) }
                }
                items(entries, key = { it.id }) { entry ->
                    val classification = state.classifications[entry.id] ?: pendingClassification
                    Card(
                        modifier = Modifier.fillMaxWidth().clickable(enabled = !state.refreshing) { onOpen(entry) },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(classification.category.label, color = MaterialTheme.colorScheme.primary,
                                    fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.labelMedium)
                                Text(formatDate(entry.receivedAtEpochSeconds), style = MaterialTheme.typography.labelSmall)
                            }
                            Text(senderLabel(entry), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodySmall)
                            Text(entry.subject?.takeIf { it.isNotBlank() } ?: "(kein Betreff)",
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (entry.seen) FontWeight.Normal else FontWeight.Bold,
                                style = MaterialTheme.typography.titleMedium)
                            if (classification.category == MailCategory.UNREADABLE) {
                                Text(classification.reason, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MessageScreen(state: Screen.Message, onBack: () -> Unit) {
    var showHtml by rememberSaveable(state.entry.id) { mutableStateOf(false) }
    val body = state.body
    val classification = state.inbox.classifications[state.entry.id] ?: pendingClassification
    val context = LocalContext.current
    var copyFeedback by rememberSaveable(state.entry.id) { mutableStateOf(false) }
    var time by androidx.compose.runtime.remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    androidx.compose.runtime.LaunchedEffect(state.entry.id, classification.extractedCode, body?.text, state.inbox.demo) {
        time = System.currentTimeMillis() / 1000
        while (classification.extractedCode != null && !state.inbox.demo &&
            codeIsCurrent(state.entry.receivedAtEpochSeconds, body?.text, time)
        ) {
            kotlinx.coroutines.delay(1_000)
            time = System.currentTimeMillis() / 1000
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Zurück") }
            Box(Modifier.weight(1f))
            if (body?.html != null && body.text != null) {
                TextButton(onClick = { showHtml = !showHtml }) {
                    Text(if (showHtml) "Als Text" else "Als HTML")
                }
            }
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text(
                state.entry.subject?.takeIf { it.isNotBlank() } ?: "(kein Betreff)",
                style = MaterialTheme.typography.titleLarge,
                maxLines = 3, overflow = TextOverflow.Ellipsis,
            )
            Text(senderLabel(state.entry, withAddress = true), style = MaterialTheme.typography.bodyMedium)
            when (state.entry.signals.senderAuth) {
                ch.emailrethink.transport.SenderAuth.Fail -> ErrorText("Absender nicht bestätigt")
                ch.emailrethink.transport.SenderAuth.Unknown -> Text("Absenderprüfung unbekannt")
                ch.emailrethink.transport.SenderAuth.Pass -> Unit
            }
            Text(formatDate(state.entry.receivedAtEpochSeconds), style = MaterialTheme.typography.bodySmall)
            Text(classification.category.hint, color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
            Text("Warum hier? ${classification.reason}", style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp))
            val facts = mailFacts(classification.category, body?.text)
            if (facts.isNotEmpty()) {
                Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        facts.forEach { fact ->
                            Text(fact.label, style = MaterialTheme.typography.labelMedium)
                            Text(fact.value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            classification.extractedCode?.takeIf { body != null }?.let { code ->
                val valid = state.inbox.demo || codeIsCurrent(state.entry.receivedAtEpochSeconds, body?.text, time)
                Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(code, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                        Button(enabled = valid, onClick = {
                            if (state.inbox.demo || codeIsCurrent(state.entry.receivedAtEpochSeconds, body?.text, System.currentTimeMillis() / 1000)) {
                                context.getSystemService(ClipboardManager::class.java)?.let { clipboard ->
                                    copySensitiveCode(clipboard, code)
                                    copyFeedback = true
                                }
                            }
                        }) { Text(if (!valid) "Code möglicherweise abgelaufen" else if (copyFeedback) "Kopiert" else "Code kopieren") }
                        Text("Gültigkeit gemäss Absender prüfen.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top = 12.dp))
        when {
            state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            state.error != null -> Column(Modifier.padding(20.dp)) { ErrorText(state.error) }
            body == null || (body.text == null && body.html == null) ->
                Text("Diese Nachricht enthält keinen darstellbaren Text.", Modifier.padding(20.dp))
            body.html != null && (showHtml || body.text == null) -> Column(Modifier.fillMaxSize()) {
                Text(
                    "HTML-Ansicht ohne JavaScript und ohne externe Inhalte (Bilder, Tracker).",
                    Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
                SafeHtmlView(body.html.orEmpty(), Modifier.fillMaxSize())
            }
            else -> SelectionContainer(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Text(body.text.orEmpty(), Modifier.padding(20.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun ErrorText(message: String) {
    Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

private fun senderLabel(entry: InboxEntry, withAddress: Boolean = false): String {
    val name = entry.senderName?.takeIf { it.isNotBlank() }
    val address = entry.senderAddress?.takeIf { it.isNotBlank() }
    return when {
        name != null && address != null && withAddress -> "$name <$address>"
        name != null && address != null -> "$name · ${address.substringAfterLast('@')}"
        name != null -> name
        address != null -> address
        else -> "(unbekannter Absender)"
    }
}

private fun formatDate(epochSeconds: Long): String =
    if (epochSeconds <= 0) {
        ""
    } else {
        DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(epochSeconds * 1000))
    }

private fun copySensitiveCode(clipboard: ClipboardManager, value: String) {
    val clip = ClipData.newPlainText("Email Rethink", value)
    val token = java.util.UUID.randomUUID().toString()
    clip.description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
        putString("ch.emailrethink.clip.id", token)
    }
    clipboard.setPrimaryClip(clip)
    Handler(Looper.getMainLooper()).postDelayed({
        // Only clear our own clip; Android may deny access when in the background.
        runCatching {
            if (clipboard.primaryClipDescription?.extras?.getString("ch.emailrethink.clip.id") == token) {
                clipboard.clearPrimaryClip()
            }
        }
    }, 60_000)
}

/** Asks once for notification permission (Android 13+), only after a real account exists. */
@Composable
private fun NotificationPermissionRequest(enabled: Boolean) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    var asked by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    androidx.compose.runtime.LaunchedEffect(enabled) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (enabled && !asked && !granted) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

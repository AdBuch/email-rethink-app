package ch.emailrethink.desktop

import ch.emailrethink.transport.*
import ch.emailrethink.classify.*
import java.awt.*
import java.awt.datatransfer.StringSelection
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.swing.*
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val ink = Color(0x172B37)
private val muted = Color(0x52646C)
private val paper = Color(0xF1F3F1)
private val accent = Color(0x146B65)

private fun loadNativeLibrary() {
    val location = java.io.File(DesktopWindow::class.java.protectionDomain.codeSource.location.toURI())
    val directory = if (location.isFile) location.canonicalFile.parentFile.resolve("native")
        else java.io.File(checkNotNull(System.getProperty("emailrethink.developmentNativeDir")))
    val expected = directory.resolve(System.mapLibraryName("mail_transport"))
    check(expected.isFile && expected.canonicalFile == expected.absoluteFile && directory.canonicalFile == directory.absoluteFile) {
        "Native Bibliothek fehlt oder liegt ausserhalb der Distribution: $expected"
    }
    System.setProperty("jna.nosys", "true")
    System.setProperty("jna.library.path", directory.canonicalPath)
    System.setProperty("uniffi.component.mail_transport.libraryOverride", expected.canonicalPath)
    val loaded = com.sun.jna.NativeLibrary.getInstance(expected.canonicalPath)
    check(loaded.file.canonicalFile == expected.canonicalFile) { "Unerwarteter Bibliothekspfad" }
    check(ch.emailrethink.transport.rust.transportVersion().isNotBlank())
}

fun main(args: Array<String>) {
    loadNativeLibrary()
    if ("--smoke-test" in args) {
        println("Desktop: Rust/UniFFI aus Distributionsverzeichnis geladen.")
        return
    }
    SwingUtilities.invokeLater {
        UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName())
        DesktopWindow("--demo" in args).isVisible = true
    }
}

private data class DesktopMessage(
    val header: MailHeader,
    val body: MailBody?,
    val classification: MailClassification,
)

private fun present(header: MailHeader, body: MailBody? = null) =
    DesktopMessage(header, body, classifyMail(header.senderAddress, header.subject, body, header.signals))

private class DesktopWindow(private val demoEnabled: Boolean) : JFrame("Email Rethink") {
    private val transport: MailTransport = RustMailTransport()
    private var config: ImapAccountConfig? = null
    private var password: String? = null
    private var accountLabel = "Kein Konto"
    private var validity = 0L
    private var messages = emptyList<DesktopMessage>()
    private var section = MailboxSection.POLE
    private var busy = false
    private var rebuilding = false
    private val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var liveJob: Job? = null
    private var liveGeneration = 0L

    private val status = JLabel()
    private val account = JLabel()
    private val heading = JLabel()
    private val search = JTextField()
    private val model = DefaultListModel<DesktopMessage>()
    private val list = JList(model)
    private val detail = JPanel(BorderLayout())
    private val sections = mutableMapOf<MailboxSection, JButton>()
    private val refresh = JButton("Aktualisieren")
    private val connect = JButton("Konto verbinden")
    private val demo = JButton("Demo öffnen")

    init {
        defaultCloseOperation = EXIT_ON_CLOSE
        minimumSize = Dimension(850, 560)
        size = Dimension(1180, 780)
        setLocationRelativeTo(null)
        contentPane.background = paper
        contentPane.add(sidebar(), BorderLayout.WEST)
        contentPane.add(workspace(), BorderLayout.CENTER)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                stopLive()
                liveScope.cancel()
                password = null
            }
            override fun windowClosed(e: WindowEvent) {
                stopLive()
                liveScope.cancel()
                password = null
            }
        })
        try {
            if (demoEnabled) openDemo() else { populate(); setStatus("Bitte Konto verbinden") }
        } catch (error: LinkageError) {
            setStatus("Rust-Bibliothek konnte nicht geladen werden. Bitte passenden Desktop-Build verwenden.", true)
        }
    }

    private fun sidebar() = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        background = ink
        border = EmptyBorder(28, 18, 20, 18)
        preferredSize = Dimension(208, 600)
        add(JLabel("email rethink").apply {
            foreground = Color.WHITE
            font = font.deriveFont(Font.BOLD, 23f)
        })
        add(Box.createVerticalStrut(8))
        add(account.apply { foreground = Color(0xC2D5D0) })
        add(Box.createVerticalStrut(30))
        MailboxSection.entries.forEach { destination ->
            val button = JButton(destination.title).apply {
                horizontalAlignment = SwingConstants.LEFT
                isFocusPainted = true
                maximumSize = Dimension(Int.MAX_VALUE, 38)
                alignmentX = Component.LEFT_ALIGNMENT
                addActionListener { section = destination; populate() }
            }
            sections[destination] = button
            add(button)
            add(Box.createVerticalStrut(5))
        }
        add(Box.createVerticalGlue())
        for (button in if (demoEnabled) listOf(connect, demo) else listOf(connect)) {
            button.maximumSize = Dimension(Int.MAX_VALUE, 38)
            button.alignmentX = Component.LEFT_ALIGNMENT
            add(button)
            add(Box.createVerticalStrut(8))
        }
        connect.addActionListener { configure() }
        demo.addActionListener { openDemo() }
    }

    private fun workspace() = JPanel(BorderLayout(0, 10)).apply {
        background = paper
        border = EmptyBorder(24, 24, 16, 24)
        val top = JPanel(BorderLayout(14, 8)).apply {
            isOpaque = false
            heading.font = heading.font.deriveFont(Font.BOLD, 29f)
            heading.foreground = ink
            add(heading, BorderLayout.NORTH)
            add(search.apply {
                toolTipText = "Absender oder Betreff suchen"
                putClientProperty("JTextField.placeholderText", "Suchen")
            }, BorderLayout.CENTER)
            add(refresh, BorderLayout.EAST)
        }
        add(top, BorderLayout.NORTH)
        search.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(event: DocumentEvent) = populate()
            override fun removeUpdate(event: DocumentEvent) = populate()
            override fun changedUpdate(event: DocumentEvent) = populate()
        })
        refresh.addActionListener { refreshInbox() }
        list.selectionMode = ListSelectionModel.SINGLE_SELECTION
        list.fixedCellHeight = 100
        list.cellRenderer = ListCellRenderer { _, value, _, selected, focused ->
            JPanel(BorderLayout(0, 6)).apply {
                background = if (selected) Color(0xD9EAE4) else Color.WHITE
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 0, 1, 0, Color(0xE0E6E2)),
                    EmptyBorder(12, 14, 10, 14),
                )
                val meta = JPanel(BorderLayout()).apply {
                    isOpaque = false
                    add(plainLabel(listOfNotNull(value.header.senderName, value.header.senderAddress).joinToString(" · ").ifBlank { "Unbekannt" }), BorderLayout.CENTER)
                    add(JLabel(value.classification.category.label).apply {
                        foreground = accent
                        if (value.classification.category == MailCategory.UNREADABLE) toolTipText = value.classification.reason
                    }, BorderLayout.EAST)
                }
                add(meta, BorderLayout.NORTH)
                add(plainLabel(value.header.subject ?: "(kein Betreff)").apply {
                    foreground = ink
                    font = font.deriveFont(if (value.header.seen) Font.PLAIN else Font.BOLD, 15f)
                }, BorderLayout.CENTER)
                add(JLabel(formatTime(value.header.internalDateEpochSeconds)).apply { foreground = muted }, BorderLayout.SOUTH)
                if (focused) border = BorderFactory.createLineBorder(accent, 2)
            }
        }
        list.addListSelectionListener {
            if (!it.valueIsAdjusting && !rebuilding) list.selectedValue?.let(::openMessage)
        }
        detail.background = Color.WHITE
        val split = JSplitPane(JSplitPane.HORIZONTAL_SPLIT, JScrollPane(list), detail).apply {
            resizeWeight = 0.43
            dividerLocation = 380
            border = null
        }
        add(split, BorderLayout.CENTER)
        add(status.apply { foreground = muted }, BorderLayout.SOUTH)
    }

    private fun openDemo() {
        if (busy || !demoEnabled) return
        stopLive()
        config = null
        password = null
        validity = 0L
        accountLabel = "Demo-Postfach"
        messages = demoMailbox(Instant.now().epochSecond).map { present(it.header, it.body) }
        section = MailboxSection.POLE
        populate()
        setStatus("Beispieldaten · lokal · keine Verbindung zum Mailserver")
    }

    private fun populate(selectedUid: Long? = list.selectedValue?.header?.uid) {
        rebuilding = true
        val query = search.text.trim()
        val visible = messages.filter {
            section.includes(it.classification) && (query.isEmpty() ||
                listOf(it.header.senderName, it.header.senderAddress, it.header.subject)
                    .any { field -> field?.contains(query, ignoreCase = true) == true })
        }
        account.putClientProperty("html.disable", true)
        account.text = accountLabel
        heading.text = "${section.title}  ·  ${visible.size}"
        sections.forEach { (destination, button) ->
            button.text = "${destination.title}  ${messages.count { destination.includes(it.classification) }}"
            button.isEnabled = destination != section
        }
        model.clear()
        visible.forEach(model::addElement)
        val selected = visible.firstOrNull { it.header.uid == selectedUid }
        if (selected != null) list.setSelectedValue(selected, true)
        rebuilding = false
        showDetail(selected)
    }

    private fun configure() {
        if (busy) return
        val email = JTextField()
        val host = JTextField()
        val port = JTextField("993")
        val user = JTextField()
        val secret = JPasswordField()
        val fields = JPanel(GridLayout(0, 2, 8, 8)).apply {
            for ((label, field) in listOf(
                "E-Mail-Adresse" to email, "IMAPS-Server" to host, "TLS-Port" to port,
                "Benutzername (optional)" to user, "Passwort / App-Passwort" to secret,
            )) { add(JLabel(label)); add(field) }
        }
        val result = JOptionPane.showConfirmDialog(this, fields,
            "Konto verbinden · nur für diese Sitzung", JOptionPane.OK_CANCEL_OPTION)
        val chars = secret.password
        val pw = String(chars)
        chars.fill('\u0000')
        secret.text = ""
        if (result != JOptionPane.OK_OPTION) return
        val number = port.text.toIntOrNull()
        if (email.text.isBlank() || host.text.isBlank() || number == null || number !in 1..65535 || pw.isEmpty()) {
            setStatus(MailErrorKind.INVALID_INPUT.userMessage, true)
            return
        }
        val candidate = ImapAccountConfig(host.text.trim(), number, user.text.trim().ifBlank { email.text.trim() })
        work("Verbinde mit dem Mailserver …", {
            transport.fetchInbox(candidate, pw)
        }) { snapshot ->
            config = candidate
            password = pw
            accountLabel = email.text.trim()
            messages = emptyList()
            validity = 0
            section = MailboxSection.POLE
            applySnapshot(snapshot)
            startLive(candidate, pw)
        }
    }

    private fun stopLive() {
        liveGeneration++
        liveJob?.cancel()
        liveJob = null
    }

    /** Network work stays off the EDT. Swing state is touched only via invokeLater. */
    private fun startLive(target: ImapAccountConfig, secret: String) {
        stopLive()
        val generation = liveGeneration
        val initialKnown = InboxSnapshot(validity, emptyList(), messages.map { it.header }).knownBodyStructures()
        liveJob = liveScope.launch {
            var known = initialKnown
            var backoff = 5_000L
            fun report(text: String, error: Boolean = false) {
                SwingUtilities.invokeLater {
                    if (generation == liveGeneration && !busy) setStatus(text, error)
                }
            }
            while (isActive) {
                try {
                    report("Live: synchronisiert · Maildaten nur im Arbeitsspeicher")
                    val connection = transport.openLiveInbox(target, secret, known = known)
                    try {
                        val snapshot = connection.snapshot
                        known = snapshot.knownBodyStructures()
                        SwingUtilities.invokeLater {
                            if (generation == liveGeneration && config == target && !busy) {
                                applySnapshot(snapshot)
                                setStatus("Live: wartet auf neue Mails · Maildaten nur im Arbeitsspeicher")
                            }
                        }
                        when (connection.waitForChange()) {
                            IdleOutcome.Changed, IdleOutcome.TimedOut -> backoff = 5_000L
                            IdleOutcome.Unsupported -> {
                                report("Server unterstützt kein IMAP IDLE · manuell aktualisieren")
                                break
                            }
                        }
                    } finally {
                        connection.close()
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: MailTransportException) {
                    if (error.kind.requiresAttention) {
                        SwingUtilities.invokeLater {
                            if (generation == liveGeneration) {
                                if (error.kind == MailErrorKind.AUTHENTICATION_FAILED) {
                                    password = null
                                    stopLive()
                                }
                                setStatus("Live pausiert · ${error.kind.userMessage}", true)
                            }
                        }
                        break
                    }
                    report("Live: Verbindung unterbrochen · neuer Versuch folgt", true)
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(300_000L)
                }
            }
        }
    }

    private fun refreshInbox() {
        if (config == null) { if (demoEnabled) openDemo(); return }
        val target = config ?: return
        val secret = password ?: return
        val known = InboxSnapshot(validity, emptyList(), messages.map { it.header }).knownBodyStructures()
        work("Synchronisiere …", { transport.fetchInbox(target, secret, known = known) }, ::applySnapshot)
    }

    private fun applySnapshot(snapshot: InboxSnapshot) {
        val previous = if (validity == snapshot.uidValidity) messages.associateBy { it.header.uid } else emptyMap()
        validity = snapshot.uidValidity
        messages = snapshot.headers.map { header ->
            val old = previous[header.uid]
            if (old != null && old.header.senderAddress == header.senderAddress &&
                old.header.subject == header.subject && old.header.signals == header.signals
            ) {
                old.copy(header = header)
            } else present(header, old?.body)
        }
        populate()
        setStatus("Synchronisiert · ${messages.size} Nachrichten · Maildaten nur im Arbeitsspeicher")
    }

    private fun openMessage(message: DesktopMessage) {
        showDetail(message)
        if (message.body != null || busy) return
        val target = config ?: return
        val secret = password ?: return
        val uid = message.header.uid
        work("Lade Nachricht …", {
            transport.fetchBody(target, secret, validity, uid)
        }) { body ->
            messages = messages.map { if (it.header.uid == uid) present(it.header, body) else it }
            populate(list.selectedValue?.header?.uid)
            if (list.selectedValue == null) showDetail(messages.firstOrNull { it.header.uid == uid })
            setStatus("Nachricht geladen · nur im Arbeitsspeicher")
        }
    }

    private fun showDetail(message: DesktopMessage?) {
        detail.removeAll()
        if (message == null) {
            detail.add(JLabel("Wähle eine Nachricht aus.", SwingConstants.CENTER), BorderLayout.CENTER)
        } else {
            val header = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = Color.WHITE
                border = EmptyBorder(24, 24, 16, 24)
                add(JLabel(message.classification.category.hint.uppercase()).apply { foreground = accent })
                add(Box.createVerticalStrut(12))
                add(JTextArea(message.header.subject ?: "(kein Betreff)").apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    background = Color.WHITE
                    foreground = ink
                    font = font.deriveFont(Font.BOLD, 23f)
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                add(plainLabel(listOfNotNull(message.header.senderName, message.header.senderAddress).joinToString(" · ").ifBlank { "Unbekannt" }))
                when (message.header.signals.senderAuth) {
                    ch.emailrethink.transport.SenderAuth.Fail -> add(plainLabel("Absender nicht bestätigt"))
                    ch.emailrethink.transport.SenderAuth.Unknown -> add(plainLabel("Absenderprüfung unbekannt"))
                    ch.emailrethink.transport.SenderAuth.Pass -> Unit
                }
                add(Box.createVerticalStrut(10))
                add(JTextArea("Warum hier? ${message.classification.reason}").apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    background = paper
                    foreground = muted
                    border = EmptyBorder(10, 10, 10, 10)
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                val facts = mailFacts(message.classification.category, message.body?.text)
                if (facts.isNotEmpty()) {
                    val factPanel = JPanel(GridLayout(0, 1, 0, 6)).apply {
                        background = paper
                        border = EmptyBorder(12, 12, 12, 12)
                        alignmentX = Component.LEFT_ALIGNMENT
                        for (fact in facts) {
                            add(JLabel(fact.label).apply { foreground = muted })
                            add(plainLabel(fact.value).apply { font = font.deriveFont(Font.BOLD, 21f); foreground = ink })
                        }
                    }
                    add(Box.createVerticalStrut(12))
                    add(factPanel)
                }
                message.classification.extractedCode?.takeIf { message.body != null }?.let { code ->
                    add(Box.createVerticalStrut(12))
                    add(JLabel(code).apply { font = font.deriveFont(Font.BOLD, 32f); foreground = accent })
                    add(JButton("Code kopieren").apply {
                        fun valid() = config == null || codeIsCurrent(
                            message.header.internalDateEpochSeconds, message.body?.text, Instant.now().epochSecond,
                        )
                        isEnabled = valid()
                        if (!isEnabled) text = "Code möglicherweise abgelaufen"
                        addActionListener {
                            if (valid()) {
                                copyCode(code)
                                val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
                                setStatus(if (windows) {
                                    "Code kopiert · Windows-Verlauf (Win+V) und Cloud-Sync können ihn speichern."
                                } else "Code kopiert · Gültigkeit beim Absender prüfen")
                            } else {
                                isEnabled = false
                                text = "Code möglicherweise abgelaufen"
                            }
                        }
                    })
                }
            }
            val text = JTextArea(message.body?.text ?: if (message.body == null) "Nachricht wird beim Öffnen geladen." else
                "Kein darstellbarer Textinhalt.").apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                foreground = ink
                background = Color.WHITE
                font = font.deriveFont(15f)
                border = EmptyBorder(16, 24, 24, 24)
            }
            if (message.body == null && config != null) {
                header.add(JButton("Nachricht laden").apply { addActionListener { openMessage(message) } })
            }
            detail.add(header, BorderLayout.NORTH)
            detail.add(JScrollPane(text).apply { border = null }, BorderLayout.CENTER)
        }
        detail.revalidate()
        detail.repaint()
    }

    private fun setStatus(message: String, error: Boolean = false) {
        status.text = message
        status.foreground = if (error) Color(0xA62B35) else muted
    }

    private fun <T> work(label: String, operation: suspend () -> T, success: (T) -> Unit) {
        if (busy) return
        busy = true
        list.isEnabled = false
        refresh.isEnabled = false
        connect.isEnabled = false
        demo.isEnabled = false
        setStatus(label)
        object : SwingWorker<T, Unit>() {
            override fun doInBackground(): T = runBlocking { operation() }
            override fun done() {
                try {
                    success(get())
                } catch (error: Exception) {
                    val cause = error.cause ?: error
                    if ((cause as? MailTransportException)?.kind == MailErrorKind.AUTHENTICATION_FAILED) {
                        password = null
                        stopLive()
                    }
                    val message = (cause as? MailTransportException)?.kind?.userMessage
                        ?: MailErrorKind.UNKNOWN.userMessage
                    setStatus(message, true)
                } finally {
                    busy = false
                    list.isEnabled = true
                    refresh.isEnabled = true
                    connect.isEnabled = true
                    demo.isEnabled = true
                }
            }
        }.execute()
    }
}

private val dateFormat = DateTimeFormatter.ofPattern("dd.MM. · HH:mm").withZone(ZoneId.systemDefault())
private fun formatTime(seconds: Long) = if (seconds > 0) dateFormat.format(Instant.ofEpochSecond(seconds)) else ""

private fun plainLabel(value: String): JLabel = JLabel().apply {
    putClientProperty("html.disable", true)
    text = value
}

private fun copyCode(code: String) {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    val selection = StringSelection(code)
    clipboard.setContents(selection, null)
    Timer(60_000) {
        // Avoid clearing a newer clipboard entry (including another equal string).
        runCatching {
            if (clipboard.getContents(null) === selection) clipboard.setContents(StringSelection(""), null)
        }
    }.apply { isRepeats = false; start() }
}

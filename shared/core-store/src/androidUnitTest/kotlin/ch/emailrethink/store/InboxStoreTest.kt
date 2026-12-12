package ch.emailrethink.store

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import ch.emailrethink.store.db.MailDatabase
import ch.emailrethink.transport.InboxSnapshot
import ch.emailrethink.transport.HeaderSignals
import ch.emailrethink.transport.MailBody
import ch.emailrethink.classify.MailCategory
import ch.emailrethink.classify.MailClassification
import ch.emailrethink.transport.MailHeader
import ch.emailrethink.transport.BodyStructureState
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Prüft die Speicherlogik mit einer In-Memory-SQLite auf der JVM.
 * Die Verschlüsselung selbst (SQLCipher) ist hier bewusst nicht Gegenstand.
 */
class InboxStoreTest {
    private val account = StoredAccount("konto-1", "test@example.org", "imap.example.org", 993, "test")

    private fun newStore(): InboxStore {
        val driver = JdbcSqliteDriver(
            JdbcSqliteDriver.IN_MEMORY,
            Properties().apply { put("foreign_keys", "true") },
        )
        MailDatabase.Schema.create(driver)
        return InboxStore(MailDatabase(driver), driver).also { it.saveAccount(account) }
    }

    private fun header(uid: Long, subject: String, seen: Boolean = false) =
        MailHeader(uid, "Absender $uid", "a$uid@example.org", subject, 1_700_000_000L + uid, "<$uid@example.org>", seen)

    private fun snapshot(uidValidity: Long, vararg headers: MailHeader) =
        InboxSnapshot(uidValidity, listOf("INBOX"), headers.sortedByDescending { it.uid })

    @Test
    fun kontoWirdGespeichertUndGelesen() {
        val store = newStore()
        assertEquals(account, store.account())
    }

    @Test
    fun leereInboxIstNachErstemSyncBekannt() {
        val store = newStore()
        assertEquals(false, store.hasInboxSnapshot(account.id))
        store.applySnapshot(account.id, snapshot(7))
        assertEquals(true, store.hasInboxSnapshot(account.id))
    }

    @Test
    fun momentaufnahmeWirdNeuesteZuerstGeliefert() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "eins"), header(2, "zwei"), header(3, "drei")))

        val inbox = store.inbox(account.id, 50)
        assertEquals(listOf(3L, 2L, 1L), inbox.map { it.uid })
        assertEquals("drei", inbox.first().subject)
        assertEquals(7L, inbox.first().uidValidity)
        assertEquals(2, store.inbox(account.id, 2).size)
    }

    @Test
    fun headerSignaleBleibenErhalten() {
        val store = newStore()
        val signals = HeaderSignals("<mailto:list@example.org>", "<list.example.org>", "bulk",
            "auto-generated", listOf("1:Rechnung.pdf", "Zürich.pkpass"))
        store.applySnapshot(account.id, snapshot(7, header(1, "Ausgabe").copy(signals = signals)))
        assertEquals(signals, store.inbox(account.id, 50).single().signals)
    }

    @Test
    fun bodystructureCacheGiltNurFuerDieGespeicherteUidValidity() {
        val store = newStore()
        val invoice = header(1, "Rechnung").copy(
            signals = HeaderSignals(attachmentNames = listOf("rechnung.pdf")),
            bodyStructureState = BodyStructureState.Loaded,
        )
        val failed = header(2, "Tief").copy(bodyStructureState = BodyStructureState.Unavailable)
        val empty = header(3, "Text").copy(bodyStructureState = BodyStructureState.Loaded)
        store.applySnapshot(account.id, snapshot(7, invoice, failed, empty, header(4, "Noch offen")))
        val known = assertNotNull(store.knownBodyStructures(account.id))
        assertEquals(7L, known.uidValidity)
        assertEquals(listOf(3L, 2L, 1L), known.entries.map { it.uid })
        assertEquals(BodyStructureState.Unavailable, known.entries.first { it.uid == 2L }.state)
        assertEquals(listOf("rechnung.pdf"), known.entries.first { it.uid == 1L }.attachmentNames)
        store.applySnapshot(account.id, snapshot(8, header(1, "Neu")))
        assertEquals(8L, store.knownBodyStructures(account.id)?.uidValidity)
        assertEquals(emptyList(), store.knownBodyStructures(account.id)?.entries)
        store.close()
    }

    @Test
    fun nichtLesbarerHeaderVerwirftKlassifikationscacheUndBleibtGespeichert() {
        val store = newStore()
        val normal = header(1, "Nachricht nicht lesbar")
        store.applySnapshot(account.id, snapshot(7, normal))
        val id = store.inbox(account.id, 50).single().id
        fun classify() = store.getOrClassify(id, 5) { entry, _ ->
            if (entry.signals.headerUnreadable) MailClassification(MailCategory.UNREADABLE, "Kopfzeilen", onPole = false)
            else MailClassification(MailCategory.IMPORTANT, "Normal", onPole = true)
        }
        assertEquals(true, classify()?.onPole)
        store.applySnapshot(account.id, snapshot(7, normal.copy(signals = HeaderSignals(headerUnreadable = true))))
        assertEquals(true, store.inbox(account.id, 50).single().signals.headerUnreadable)
        assertEquals(MailCategory.UNREADABLE, classify()?.category)
        assertEquals(false, classify()?.onPole)
        store.close()
    }

    @Test
    fun wiederholterAbrufAktualisiertUndBehaeltInhalte() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "eins"), header(2, "zwei")))
        val id = store.inbox(account.id, 50).first { it.uid == 2L }.id
        store.saveBody(id, MailBody("Text", "<p>Text</p>"), 1L)

        store.applySnapshot(account.id, snapshot(7, header(1, "eins"), header(2, "zwei", seen = true), header(3, "drei")))

        val inbox = store.inbox(account.id, 50)
        assertEquals(3, inbox.size)
        assertEquals(true, inbox.first { it.uid == 2L }.seen)
        assertEquals(MailBody("Text", "<p>Text</p>"), store.body(id))
    }

    @Test
    fun klassifikationWirdNurBeiNeuenSignalenOderRegelversionNeuBerechnet() {
        val store = newStore()
        val header = header(1, "Code")
        store.applySnapshot(account.id, snapshot(7, header))
        val id = store.inbox(account.id, 50).single().id
        var calls = 0
        fun classify(version: Long) = store.getOrClassify(id, version) { entry, body ->
            calls++
            MailClassification(
                if (entry.signals.listId != null) MailCategory.NEWSLETTER else MailCategory.CODE,
                body?.text ?: "Header", "482913", entry.signals.listId == null,
            )
        }
        val expected = MailClassification(MailCategory.CODE, "Header", "482913", true)
        assertEquals(expected, classify(1))
        assertEquals(expected, classify(1))
        store.applySnapshot(account.id, snapshot(7, header.copy(seen = true)))
        assertEquals(expected, classify(1))
        assertEquals(1, calls)

        store.saveBody(id, MailBody("Inhalt", "<p>Inhalt</p>"), 1)
        assertEquals("Inhalt", classify(1)?.reason)
        assertEquals(2, calls)
        store.saveBody(id, MailBody("Inhalt", "<p>Anderes HTML</p>"), 2)
        assertEquals("Inhalt", classify(1)?.reason)
        assertEquals(2, calls)

        assertEquals("Inhalt", classify(2)?.reason)
        assertEquals(3, calls)
        store.applySnapshot(account.id, snapshot(7, header.copy(signals = HeaderSignals(listId = "<test>"))))
        assertEquals(MailCategory.NEWSLETTER, classify(2)?.category)
        assertEquals(4, calls)
        store.applySnapshot(account.id, snapshot(8, header))
        assertNull(classify(2))
        assertEquals(4, calls)
    }

    @Test
    fun geaenderteAbsenderpruefungVerwirftKlassifikationscache() {
        val store = newStore()
        val header = header(1, "Ihr Code")
        store.applySnapshot(account.id, snapshot(7, header))
        val id = store.inbox(account.id, 50).single().id
        fun classify() = store.getOrClassify(id, 3) { entry, _ ->
            MailClassification(MailCategory.CODE, entry.signals.senderAuth.name,
                onPole = entry.signals.senderAuth == ch.emailrethink.transport.SenderAuth.Pass)
        }
        assertEquals(false, classify()?.onPole)
        store.applySnapshot(account.id, snapshot(7, header.copy(signals = HeaderSignals(senderAuth = ch.emailrethink.transport.SenderAuth.Pass))))
        assertEquals(true, classify()?.onPole)
        store.applySnapshot(account.id, snapshot(7, header.copy(signals = HeaderSignals(senderAuth = ch.emailrethink.transport.SenderAuth.Fail))))
        assertEquals(false, classify()?.onPole)
        assertEquals("Fail", classify()?.reason)
        store.close()
    }

    @Test
    fun unbekannteCacheKategorieWirdNeuKlassifiziert() {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        MailDatabase.Schema.create(driver)
        val database = MailDatabase(driver)
        val store = InboxStore(database, driver)
        store.saveAccount(account)
        store.applySnapshot(account.id, snapshot(7, header(1, "Test")))
        val id = store.inbox(account.id, 50).single().id
        database.mailQueries.upsertClassification(id, "UNBEKANNT", "alt", null, 0, 2)
        val expected = MailClassification(MailCategory.IMPORTANT, "Neu", onPole = true)
        var calls = 0
        repeat(2) {
            assertEquals(expected, store.getOrClassify(id, 2) { _, _ -> calls++; expected })
        }
        assertEquals(1, calls)
        assertEquals("IMPORTANT", database.mailQueries.selectClassification(id).executeAsOne().category)
        store.close()
    }

    @Test
    fun migrationVonJederVersionErhaeltEchteNachrichtenUndInhalte() {
        val baseline = java.io.File("src/commonMain/sqldelight/databases/1.db")
        assertEquals(6L, MailDatabase.Schema.version)
        for (oldVersion in 1L until MailDatabase.Schema.version) {
            val file = java.io.File.createTempFile("mail-migration-", ".db")
            baseline.copyTo(file, overwrite = true)
            val driver = JdbcSqliteDriver("jdbc:sqlite:${file.absolutePath}")
            try {
                driver.execute(null, "INSERT INTO account(id,email,transport_kind) VALUES ('alt','alt@example.org','imap')", 0)
                driver.execute(null, "INSERT INTO folder(id,account_id,remote_name,display_name,uid_validity) VALUES ('alt:INBOX','alt','INBOX','Posteingang',7)", 0)
                driver.execute(null, "INSERT INTO message(id,folder_id,remote_uid,subject) VALUES ('alt:INBOX:7:1','alt:INBOX',1,'Alt')", 0)
                driver.execute(null, "INSERT INTO message_body(message_id,text_content,fetched_at) VALUES ('alt:INBOX:7:1','Text',1)", 0)
                if (oldVersion > 1) MailDatabase.Schema.migrate(driver, 1L, oldVersion)
                MailDatabase.Schema.migrate(driver, oldVersion, MailDatabase.Schema.version)
                val store = InboxStore(MailDatabase(driver), driver)
                val entry = store.inbox("alt", 50).single()
                assertEquals("Alt", entry.subject)
                assertEquals(7L, entry.uidValidity)
                assertEquals("Text", store.body(entry.id)?.text)
                assertEquals(false, entry.signals.headerUnreadable)
                assertEquals(emptyList(), store.knownBodyStructures("alt")?.entries)
                assertEquals(MailCategory.IMPORTANT,
                    store.getOrClassify(entry.id, 5) { _, _ ->
                        MailClassification(MailCategory.IMPORTANT, "Neu", onPole = true)
                    }?.category)
            } finally {
                driver.close()
                file.delete()
            }
        }
    }

    @Test
    fun aufDemServerGeloeschteNachrichtVerschwindetSamtInhalt() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "eins"), header(2, "zwei"), header(3, "drei")))
        val id = store.inbox(account.id, 50).first { it.uid == 2L }.id
        store.saveBody(id, MailBody("Text", null), 1L)

        store.applySnapshot(account.id, snapshot(7, header(1, "eins"), header(3, "drei")))

        assertEquals(listOf(3L, 1L), store.inbox(account.id, 50).map { it.uid })
        assertNull(store.body(id), "Fremdschlüssel-Kaskade muss den Inhalt entfernen")
    }

    @Test
    fun uidValidityWechselVerwirftAlleAltenNachrichten() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "alt-1"), header(2, "alt-2")))
        val oldId = store.inbox(account.id, 50).first().id
        store.saveBody(oldId, MailBody("alt", null), 1L)

        // Gleiche UIDs, andere UIDVALIDITY: Es sind andere Nachrichten.
        store.applySnapshot(account.id, snapshot(8, header(1, "neu-1")))

        val inbox = store.inbox(account.id, 50)
        assertEquals(listOf("neu-1"), inbox.map { it.subject })
        assertEquals(8L, inbox.single().uidValidity)
        assertNull(store.body(oldId))
    }

    @Test
    fun leereMomentaufnahmeLeertDenPosteingang() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "eins")))
        store.applySnapshot(account.id, snapshot(7))
        assertEquals(emptyList(), store.inbox(account.id, 50))
    }

    @Test
    fun inhaltFuerEntfernteNachrichtWirdNichtGespeichert() {
        val store = newStore()
        store.saveBody("gibt-es-nicht", MailBody("x", null), 1L)
        assertNull(store.body("gibt-es-nicht"))
    }

    @Test
    fun kontoLoeschenEntferntAlles() {
        val store = newStore()
        store.applySnapshot(account.id, snapshot(7, header(1, "eins")))
        val id = store.inbox(account.id, 50).single().id
        store.saveBody(id, MailBody("x", null), 1L)

        store.deleteAccount(account.id)

        assertNull(store.account())
        assertEquals(emptyList(), store.inbox(account.id, 50))
        assertNull(store.body(id))
    }

    @Test
    fun unverschluesselteDatenbankWirdAbgelehnt() {
        // Die JDBC-SQLite ist nicht SQLCipher: genau dieser Fall muss auffallen.
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        assertFailsWith<DatabaseNotEncryptedException> { InboxStore.requireCipher(driver) }
        assertNotNull(driver)
    }
}

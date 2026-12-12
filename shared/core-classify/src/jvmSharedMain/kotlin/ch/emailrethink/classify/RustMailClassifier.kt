package ch.emailrethink.classify

import ch.emailrethink.transport.HeaderSignals
import ch.emailrethink.transport.MailBody
import ch.emailrethink.transport.rust.Category
import ch.emailrethink.transport.rust.HeaderSignals as RustHeaderSignals
import ch.emailrethink.transport.rust.classificationRulesVersion as rustClassificationRulesVersion
import ch.emailrethink.transport.rust.classifyMessage as rustClassifyMessage

val classificationRulesVersion: Long get() = rustClassificationRulesVersion().toLong()

/** Classifies the available header and optional decoded body locally. */
fun classifyMail(sender: String?, subject: String?, body: MailBody?, signals: HeaderSignals = HeaderSignals()): MailClassification {
    val result = try { rustClassifyMessage(sender, subject, body?.text?.take(250_000), RustHeaderSignals(
        signals.listUnsubscribe, signals.listId, signals.precedence, signals.autoSubmitted, signals.attachmentNames,
        ch.emailrethink.transport.rust.SenderAuth.valueOf(signals.senderAuth.name.uppercase()),
        signals.headerUnreadable,
    )) } catch (_: ch.emailrethink.transport.rust.InternalException) {
        return MailClassification(MailCategory.UNREADABLE, "Nachricht nicht lesbar", onPole = false)
    }
    return MailClassification(
        when (result.category) {
            Category.WICHTIG -> MailCategory.IMPORTANT
            Category.RECHNUNG -> MailCategory.INVOICE
            Category.VERTRAG -> MailCategory.CONTRACT
            Category.TICKET -> MailCategory.TICKET
            Category.AUTH_CODE -> MailCategory.CODE
            Category.NEWSLETTER -> MailCategory.NEWSLETTER
            Category.SYSTEM -> MailCategory.SYSTEM
            Category.UNREADABLE -> MailCategory.UNREADABLE
        },
        result.reason,
        result.extractedCode,
        result.onPole,
    )
}

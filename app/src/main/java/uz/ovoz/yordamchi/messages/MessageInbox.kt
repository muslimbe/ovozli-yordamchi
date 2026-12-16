package uz.ovoz.yordamchi.messages

/** A message that arrived on the phone. [time] is 0 when the notification did not carry one. */
data class IncomingMessage(val app: String, val sender: String, val text: String, val time: Long = 0)

/**
 * Recent incoming messages, kept in memory only. Filled by the notification listener and
 * read by the assistant. Message text never leaves the phone: it is spoken by the phone's
 * own voice and is not sent to the server.
 */
class MessageInbox(private val capacity: Int = 30) {

    private class Entry(val message: IncomingMessage, var read: Boolean = false)

    private val entries = ArrayDeque<Entry>()

    /** True while a voice session is running, so announcements do not talk over it. */
    @Volatile
    var paused: Boolean = false

    /** Adds a message. Returns false when it is already here (notifications are often re-posted). */
    @Synchronized
    fun add(message: IncomingMessage): Boolean {
        if (entries.any { it.message == message }) return false
        entries.addLast(Entry(message))
        while (entries.size > capacity) entries.removeFirst()
        return true
    }

    /** Messages not read out yet, oldest first. */
    @Synchronized
    fun unread(): List<IncomingMessage> = entries.filter { !it.read }.map { it.message }

    @Synchronized
    fun last(): IncomingMessage? = entries.lastOrNull()?.message

    @Synchronized
    fun markRead(messages: Collection<IncomingMessage>) {
        for (entry in entries) if (entry.message in messages) entry.read = true
    }

    companion object {
        /** The one inbox shared by the notification listener and the assistant. */
        val shared = MessageInbox()

        private const val MAX_SPOKEN_CHARS = 300

        /** The sentence the phone says for a message. */
        fun spoken(message: IncomingMessage): String {
            val body = if (message.text.length > MAX_SPOKEN_CHARS) {
                message.text.take(MAX_SPOKEN_CHARS).trimEnd() + ". Xabar uzun, davomi telefonda."
            } else {
                message.text
            }
            return "${message.app}. ${message.sender} yozdi: $body"
        }
    }
}

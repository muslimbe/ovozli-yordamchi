package uz.ovoz.yordamchi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.ovoz.yordamchi.messages.IncomingMessage
import uz.ovoz.yordamchi.messages.MessageInbox
import uz.ovoz.yordamchi.tools.PhoneNumber

class MessageInboxTest {

    private val inbox = MessageInbox(capacity = 3)

    @Test
    fun `a re-posted notification is not added twice`() {
        val message = IncomingMessage("Telegram", "Ali aka", "Salom", time = 100)
        assertTrue(inbox.add(message))
        assertFalse(inbox.add(message.copy()))
        assertTrue(inbox.add(message.copy(time = 200)))
        assertEquals(2, inbox.unread().size)
    }

    @Test
    fun `read messages leave the unread list but stay as the last message`() {
        val first = IncomingMessage("SMS", "Ali aka", "Bir")
        val second = IncomingMessage("SMS", "Vali", "Ikki")
        inbox.add(first)
        inbox.add(second)

        inbox.markRead(listOf(first))
        assertEquals(listOf(second), inbox.unread())

        inbox.markRead(listOf(second))
        assertTrue(inbox.unread().isEmpty())
        assertEquals(second, inbox.last())
    }

    @Test
    fun `old messages are dropped beyond capacity`() {
        repeat(5) { inbox.add(IncomingMessage("SMS", "Ali aka", "xabar $it")) }
        assertEquals(listOf("xabar 2", "xabar 3", "xabar 4"), inbox.unread().map { it.text })
    }

    @Test
    fun `an empty inbox has no last message`() {
        assertNull(inbox.last())
    }

    @Test
    fun `a long message is cut short when spoken`() {
        val short = MessageInbox.spoken(IncomingMessage("Telegram", "Ali aka", "Salom"))
        assertEquals("Telegram. Ali aka yozdi: Salom", short)

        val long = MessageInbox.spoken(IncomingMessage("Telegram", "Ali aka", "a".repeat(1000)))
        assertTrue(long.length < 400 && long.endsWith("Xabar uzun, davomi telefonda."))
    }

    @Test
    fun `phone numbers are normalised and junk is rejected`() {
        assertEquals("901234567", PhoneNumber.normalize("90 123-45-67"))
        assertEquals("+998901234567", PhoneNumber.normalize(" +998 (90) 123 45 67 "))
        assertEquals("102", PhoneNumber.normalize("102"))
        assertNull(PhoneNumber.normalize("Ali aka"))
        assertNull(PhoneNumber.normalize("12"))
        assertNull(PhoneNumber.normalize("90+1234567"))
        assertNull(PhoneNumber.normalize("1234567890123456"))
    }
}

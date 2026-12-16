package uz.ovoz.yordamchi

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.ovoz.yordamchi.messages.IncomingMessage
import uz.ovoz.yordamchi.messages.MessageInbox
import uz.ovoz.yordamchi.tools.MissedCall
import uz.ovoz.yordamchi.tools.ToolExecutor

class ToolExecutorTest {

    private val device = FakeDevice()
    private val inbox = MessageInbox()
    private val tools = ToolExecutor(device, inbox)

    private suspend fun run(name: String, vararg input: Pair<String, String>) = tools.execute(name, mapOf(*input))

    @Test
    fun `call is queued and starts only when the launch is taken`() = runTest {
        tools.onUserTurn()
        val found = run("find_contact", "name" to "Ali aka")
        assertTrue(found.text.contains("ref=c1"))

        val result = run("call_contact", "ref" to "c1")
        assertFalse(result.isError)
        assertTrue(device.launched.isEmpty())

        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:+998900000001"), device.launched)
        assertNull(tools.takePendingLaunch())
    }

    @Test
    fun `call needs a ref from find_contact`() = runTest {
        tools.onUserTurn()
        assertTrue(run("call_contact", "ref" to "c1").isError)
        assertTrue(run("call_contact", "ref" to "+998901234567").isError)
        assertNull(tools.takePendingLaunch())
    }

    @Test
    fun `sms is not sent in the turn that drafted it`() = runTest {
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")
        run("prepare_sms", "ref" to "c1", "text" to "Kechikaman")

        assertTrue(run("confirm_sms").isError)
        assertTrue(device.sent.isEmpty())
    }

    @Test
    fun `sms is sent once after the user speaks again`() = runTest {
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")
        run("prepare_sms", "ref" to "c1", "text" to "Kechikaman")

        tools.onUserTurn()
        assertFalse(run("confirm_sms").isError)
        assertEquals(listOf("+998900000002" to "Kechikaman"), device.sent)

        assertTrue(run("confirm_sms").isError)
        assertEquals(1, device.sent.size)
    }

    @Test
    fun `changing the draft requires a new confirmation`() = runTest {
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")
        run("prepare_sms", "ref" to "c1", "text" to "Kechikaman")

        tools.onUserTurn()
        run("prepare_sms", "ref" to "c1", "text" to "Kelmayman")
        assertTrue(run("confirm_sms").isError)

        tools.onUserTurn()
        assertFalse(run("confirm_sms").isError)
        assertEquals(listOf("+998900000002" to "Kelmayman"), device.sent)
    }

    @Test
    fun `a dictated number is called only after the user speaks again`() = runTest {
        tools.onUserTurn()
        assertFalse(run("prepare_number_call", "number" to "90 123-45-67").isError)
        assertTrue(run("confirm_number_call").isError)
        assertNull(tools.takePendingLaunch())

        tools.onUserTurn()
        assertFalse(run("confirm_number_call").isError)
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:901234567"), device.launched)

        assertTrue(run("confirm_number_call").isError)
    }

    @Test
    fun `correcting the number requires a new confirmation`() = runTest {
        tools.onUserTurn()
        run("prepare_number_call", "number" to "901234567")

        tools.onUserTurn()
        run("prepare_number_call", "number" to "+998 90 765 43 21")
        assertTrue(run("confirm_number_call").isError)

        tools.onUserTurn()
        assertFalse(run("confirm_number_call").isError)
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:+998907654321"), device.launched)
    }

    @Test
    fun `something that is not a number is rejected`() = runTest {
        tools.onUserTurn()
        assertTrue(run("prepare_number_call", "number" to "Ali aka").isError)
        assertTrue(run("prepare_number_call", "number" to "12").isError)
        tools.onUserTurn()
        assertTrue(run("confirm_number_call").isError)
    }

    @Test
    fun `new messages are spoken by the phone and their text is not given to the model`() = runTest {
        inbox.add(IncomingMessage("Telegram", "Ali aka", "Ertaga soat uchda uchrashamiz"))
        inbox.add(IncomingMessage("SMS", "5544", "Kod: 918273"))
        tools.onUserTurn()

        val result = run("read_messages", "which" to "new")
        assertFalse(result.isError)
        assertTrue(result.text.contains("Ali aka (Telegram)") && result.text.contains("5544 (SMS)"))
        assertFalse(result.text.contains("uchrashamiz") || result.text.contains("918273"))

        assertEquals(
            listOf("Telegram. Ali aka yozdi: Ertaga soat uchda uchrashamiz", "SMS. 5544 yozdi: Kod: 918273"),
            tools.takePendingSpeech(),
        )
        assertTrue(tools.takePendingSpeech().isEmpty())
    }

    @Test
    fun `messages are read once and the last one can be repeated`() = runTest {
        inbox.add(IncomingMessage("Telegram", "Ali aka", "Birinchi"))
        inbox.add(IncomingMessage("Telegram", "Vali", "Ikkinchi"))
        tools.onUserTurn()

        run("read_messages", "which" to "new")
        tools.takePendingSpeech()
        assertEquals("There are no new messages.", run("read_messages", "which" to "new").text)
        assertTrue(tools.takePendingSpeech().isEmpty())

        run("read_messages", "which" to "last")
        assertEquals(listOf("Telegram. Vali yozdi: Ikkinchi"), tools.takePendingSpeech())
    }

    @Test
    fun `only the latest five of many new messages are spoken`() = runTest {
        repeat(8) { inbox.add(IncomingMessage("Telegram", "Ali aka", "xabar $it")) }
        tools.onUserTurn()

        assertTrue(run("read_messages", "which" to "new").text.startsWith("8 message(s)"))
        assertEquals((3..7).map { "Telegram. Ali aka yozdi: xabar $it" }, tools.takePendingSpeech())
        assertTrue(inbox.unread().isEmpty())
    }

    @Test
    fun `messages cannot be read without notification access`() = runTest {
        inbox.add(IncomingMessage("SMS", "Ali aka", "Salom"))
        device.messageAccess = false
        tools.onUserTurn()

        assertTrue(run("read_messages", "which" to "new").isError)
        assertTrue(tools.takePendingSpeech().isEmpty())
        assertEquals(1, inbox.unread().size)
    }

    @Test
    fun `a locked phone does not read messages or write sms but still calls`() = runTest {
        inbox.add(IncomingMessage("SMS", "Ali aka", "Salom"))
        device.locked = true
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")

        assertTrue(run("read_messages", "which" to "new").isError)
        assertTrue(tools.takePendingSpeech().isEmpty())
        assertTrue(run("prepare_sms", "ref" to "c1", "text" to "Kechikaman").isError)
        assertFalse(run("call_contact", "ref" to "c1").isError)
    }

    @Test
    fun `an sms drafted while unlocked is not sent after the phone locks`() = runTest {
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")
        run("prepare_sms", "ref" to "c1", "text" to "Kechikaman")

        device.locked = true
        tools.onUserTurn()
        assertTrue(run("confirm_sms").isError)
        assertTrue(device.sent.isEmpty())
    }

    @Test
    fun `alarm and timer are queued with the parsed time`() = runTest {
        assertFalse(run("set_alarm", "time" to "7:05").isError)
        tools.takePendingLaunch()!!.invoke()
        assertFalse(tools.execute("set_timer", mapOf("seconds" to 600)).isError)
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("alarm:7:5", "timer:600"), device.launched)
    }

    @Test
    fun `a bad time or timer length is rejected`() = runTest {
        for (time in listOf("25:00", "7:60", "yettida", "7")) assertTrue(time, run("set_alarm", "time" to time).isError)
        for (seconds in listOf("0", "-5", "90000", "o'n daqiqa")) assertTrue(seconds, run("set_timer", "seconds" to seconds).isError)
        assertNull(tools.takePendingLaunch())
    }

    @Test
    fun `volume goes up down and to a set level within bounds`() = runTest {
        run("set_volume", "level" to "up")
        assertEquals(60, device.volume)
        run("set_volume", "level" to "down")
        run("set_volume", "level" to "down")
        run("set_volume", "level" to "down")
        assertEquals(0, device.volume)
        run("set_volume", "level" to "75%")
        assertEquals(75, device.volume)
        run("set_volume", "level" to "max")
        run("set_volume", "level" to "up")
        assertEquals(100, device.volume)
        run("set_volume", "level" to "mute")
        assertEquals(0, device.volume)
        assertTrue(run("set_volume", "level" to "balandroq").isError)
    }

    @Test
    fun `an app is opened by name and an unknown one is an error`() = runTest {
        assertFalse(run("open_app", "name" to "telegram").isError)
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("app:Telegram"), device.launched)
        assertTrue(run("open_app", "name" to "Instagram").isError)
    }

    @Test
    fun `the current place is saved and found again however it is spelled`() = runTest {
        assertFalse(run("save_current_place", "name" to "uy").isError)

        for (spoken in listOf("uy", "Uyga", "уй")) {
            assertFalse(run("navigate", "destination" to spoken).isError)
            tools.takePendingLaunch()!!.invoke()
        }
        assertEquals(List(3) { "nav:uy@41.3111,69.2797" }, device.launched)
    }

    @Test
    fun `a place saved by address is navigated to by that address`() = runTest {
        run("save_place", "name" to "ish", "address" to "Amir Temur ko'chasi 107")
        run("navigate", "destination" to "ishga")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("nav:Amir Temur ko'chasi 107"), device.launched)
    }

    @Test
    fun `an unsaved destination is passed through and saved places are listed to the model`() = runTest {
        fun note() = tools.specs.first { it.name == "navigate" }.description
        assertTrue(note().contains("No places are saved yet"))

        run("save_place", "name" to "ish", "address" to "Amir Temur ko'chasi 107")
        assertTrue(note().contains("Saved places: ish."))

        run("navigate", "destination" to "Chorsu bozori")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("nav:Chorsu bozori"), device.launched)
    }

    @Test
    fun `the current place is not saved without a location`() = runTest {
        device.location = null
        assertTrue(run("save_current_place", "name" to "uy").isError)
        run("navigate", "destination" to "uy")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("nav:uy"), device.launched)
    }

    @Test
    fun `missed calls are grouped by caller and can be called back without showing the number`() = runTest {
        device.missed = listOf(
            MissedCall("Ali aka", "+998900000001", "bugun 14:05"),
            MissedCall(null, "90 123 45 67", "bugun 13:00"),
            MissedCall("Ali aka", "+998900000001", "bugun 09:10"),
            MissedCall(null, "", "kecha 22:00"),
        )
        tools.onUserTurn()

        val lines = run("missed_calls").text.lines()
        assertEquals("ref=c1 name=\"Ali aka\" when=\"bugun 14:05\" calls=2", lines[0])
        assertEquals("ref=c2 name=\"noma'lum raqam, oxiri 4567\" when=\"bugun 13:00\" calls=1", lines[1])
        assertTrue(lines[2].startsWith("name=\"yashirin raqam\""))
        assertFalse(lines.any { it.contains("901234567") || it.contains("998900000001") })

        assertFalse(run("call_contact", "ref" to "c2").isError)
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:901234567"), device.launched)
    }

    @Test
    fun `missed calls need the permission and an unlocked phone`() = runTest {
        assertEquals("There are no missed calls in the last two days.", run("missed_calls").text)

        device.missed = null
        assertTrue(run("missed_calls").isError)

        device.missed = listOf(MissedCall("Ali aka", "+998900000001", "bugun 14:05"))
        device.locked = true
        assertTrue(run("missed_calls").isError)
    }

    @Test
    fun `only one screen action is queued per reply`() = runTest {
        tools.onUserTurn()
        assertFalse(run("navigate", "destination" to "Chorsu").isError)
        assertTrue(run("play_music", "query" to "Yulduz Usmonova").isError)

        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("nav:Chorsu"), device.launched)
    }

    @Test
    fun `an action that cannot start is reported as an error`() = runTest {
        device.navigatorInstalled = false
        tools.onUserTurn()
        assertTrue(run("navigate", "destination" to "Chorsu").isError)
        assertNull(tools.takePendingLaunch())
    }

    @Test
    fun `missing parameters and unknown tools are errors`() = runTest {
        assertTrue(run("find_contact").isError)
        assertTrue(run("format_phone").isError)
    }

    @Test
    fun `reset forgets refs drafts and queued actions`() = runTest {
        tools.onUserTurn()
        run("find_contact", "name" to "Vali")
        run("prepare_sms", "ref" to "c1", "text" to "Kechikaman")
        run("navigate", "destination" to "Chorsu")

        tools.reset()
        tools.onUserTurn()
        assertTrue(run("confirm_sms").isError)
        assertTrue(run("call_contact", "ref" to "c1").isError)
        assertNull(tools.takePendingLaunch())
    }
}

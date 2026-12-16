package uz.ovoz.yordamchi

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import uz.ovoz.yordamchi.llm.BridgeBrain
import uz.ovoz.yordamchi.messages.IncomingMessage
import uz.ovoz.yordamchi.messages.MessageInbox
import uz.ovoz.yordamchi.tools.MemoryPlaceStore
import uz.ovoz.yordamchi.tools.MissedCall
import uz.ovoz.yordamchi.tools.ToolExecutor

/**
 * The whole chain except speech and the real phone: this app's code, a running bridge
 * server and the real Claude Code on the subscription. It uses the subscription a little,
 * so it runs only when asked for:
 *
 *   RUN_LIVE_TEST=1  BRIDGE_URL=ws://127.0.0.1:8787/phone  BRIDGE_TOKEN=...
 *   gradlew :app:testDebugUnitTest
 */
class BridgeLiveTest {

    private val device = FakeDevice()
    private val inbox = MessageInbox()
    private val tools = ToolExecutor(device, inbox, MemoryPlaceStore())
    private lateinit var brain: BridgeBrain

    @Before
    fun setUp() {
        val url = System.getenv("BRIDGE_URL").orEmpty()
        val token = System.getenv("BRIDGE_TOKEN").orEmpty()
        assumeTrue(System.getenv("RUN_LIVE_TEST") == "1" && url.isNotBlank() && token.isNotBlank())
        brain = BridgeBrain(url, token, tools)
        newSession()
    }

    @After
    fun tearDown() {
        if (::brain.isInitialized) brain.end()
    }

    private fun newSession() {
        tools.reset()
        device.launched.clear()
        brain.start()
    }

    private fun say(text: String): String = runBlocking {
        tools.onUserTurn()
        val started = System.currentTimeMillis()
        val reply = brain.respond(text)
        println("user: $text\nassistant (${System.currentTimeMillis() - started} ms): $reply")
        reply
    }

    @Test
    fun `call command queues a call to the right contact`() {
        assertTrue(say("Ali akaga telefon qil").isNotBlank())
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:+998900000001"), device.launched)
    }

    @Test
    fun `sms is read back first and sent only after yes`() {
        say("Valiga o'n daqiqa kechikaman deb sms yoz")
        assertTrue("SMS must not be sent before confirmation", device.sent.isEmpty())

        say("Ha, yubor")
        assertEquals(1, device.sent.size)
        assertEquals("+998900000002", device.sent.single().first)
        println("sms text: ${device.sent.single().second}")
    }

    @Test
    fun `navigation and music are queued`() {
        say("Chorsu bozoriga navigator yoq")
        tools.takePendingLaunch()!!.invoke()
        assertTrue(device.launched.single().startsWith("nav:"))

        newSession()
        say("Sherali Jo'rayevning Karvon qo'shig'ini qo'y")
        tools.takePendingLaunch()!!.invoke()
        assertTrue(device.launched.single().startsWith("music:"))
    }

    @Test
    fun `a dictated number is read back first and called only after yes`() {
        say("To'qson, bir yuz yigirma uch, qirq besh, oltmish yetti raqamiga telefon qil")
        assertTrue("must not dial before confirmation", tools.takePendingLaunch() == null)

        say("Ha, to'g'ri")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:901234567"), device.launched)
    }

    @Test
    fun `incoming messages are read by the phone and not by the model`() {
        inbox.add(IncomingMessage("Telegram", "Ali aka", "Ertaga soat uchda uchrashamiz"))
        val reply = say("Menga qanday xabarlar keldi?")

        assertEquals(listOf("Telegram. Ali aka yozdi: Ertaga soat uchda uchrashamiz"), tools.takePendingSpeech())
        assertTrue("the model was never shown the text", !reply.contains("uchrashamiz"))
    }

    @Test
    fun `alarm timer and volume`() {
        say("Ertalab yetti yarimga budilnik qo'y")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("alarm:7:30"), device.launched)

        newSession()
        say("O'n daqiqaga taymer qo'y")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("timer:600"), device.launched)

        newSession()
        say("Ovozni balandlat")
        assertEquals(60, device.volume)
    }

    @Test
    fun `a place is saved by voice and then used for navigation`() {
        say("Hozirgi joyni uy deb saqla")
        newSession()
        say("Uyga olib bor")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("nav:uy@41.3111,69.2797"), device.launched)
    }

    @Test
    fun `missed calls are listed and the caller is called back`() {
        device.missed = listOf(MissedCall("Ali aka", "+998900000001", "bugun 14:05"))
        say("Menga kim qo'ng'iroq qildi?")
        say("Unga qayta qo'ng'iroq qil")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("call:+998900000001"), device.launched)
    }

    @Test
    fun `an app is opened by name`() {
        say("Telegramni och")
        tools.takePendingLaunch()!!.invoke()
        assertEquals(listOf("app:Telegram"), device.launched)
    }

    @Test
    fun `general question gets a spoken answer and no action`() {
        say("Ikki karra ikki nechchi bo'ladi?")
        assertTrue(device.launched.isEmpty() && tools.takePendingLaunch() == null)
    }
}

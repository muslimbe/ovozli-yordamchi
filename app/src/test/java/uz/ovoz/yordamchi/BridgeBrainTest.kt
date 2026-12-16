package uz.ovoz.yordamchi

import kotlinx.coroutines.runBlocking
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.ovoz.yordamchi.llm.BridgeBrain
import uz.ovoz.yordamchi.tools.ToolExecutor
import java.util.concurrent.CopyOnWriteArrayList

class BridgeBrainTest {

    private val server = MockWebServer()
    private val device = FakeDevice()
    private val tools = ToolExecutor(device)
    private val received = CopyOnWriteArrayList<JSONObject>()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    /** A scripted bridge server: [react] decides what to send for each frame from the phone. */
    private fun serve(react: (WebSocket, JSONObject) -> Unit) {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = Unit
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = JSONObject(text)
                received += frame
                react(webSocket, frame)
            }
        }))
    }

    private fun brain(timeoutMs: Long = 5_000) =
        BridgeBrain(server.url("/phone").toString().replaceFirst("http", "ws"), "secret-token", tools, timeoutMs)

    private fun WebSocket.reply(text: String) = send(JSONObject().put("type", "reply").put("text", text).toString())

    private fun failure(block: suspend () -> Unit): String =
        assertThrows(UserFacingException::class.java) { runBlocking { block() } }.message!!

    @Test
    fun `announces its tools and starts the session before the first utterance`() = runBlocking {
        serve { ws, frame -> if (frame.getString("type") == "user") ws.reply("Salom!") }
        val brain = brain()
        brain.start()

        assertEquals("Salom!", brain.respond("salom"))
        assertEquals("Bearer secret-token", server.takeRequest().getHeader("Authorization"))
        assertEquals(listOf("hello", "session_start", "user"), received.map { it.getString("type") })

        val announced = received[0].getJSONArray("tools")
        assertEquals(tools.specs.map { it.name }, (0 until announced.length()).map { announced.getJSONObject(it).getString("name") })
        assertEquals("salom", received[2].getString("text"))
        brain.end()
    }

    @Test
    fun `runs the server's tool calls on the phone and returns the reply`() = runBlocking {
        serve { ws, frame ->
            when (frame.getString("type")) {
                "user" -> ws.send(
                    JSONObject().put("type", "tool_call").put("id", "t1").put("name", "find_contact")
                        .put("input", JSONObject().put("name", "Vali")).toString(),
                )
                "tool_result" -> ws.reply("${frame.getString("id")} ${frame.getBoolean("is_error")} ${frame.getString("text")}")
            }
        }
        val brain = brain()
        brain.start()
        tools.onUserTurn()

        assertEquals("t1 false ref=c1 name=\"Vali\" match=exact", brain.respond("Valini top"))
        brain.end()
    }

    @Test
    fun `a tool that fails on the phone is reported back as an error`() = runBlocking {
        serve { ws, frame ->
            when (frame.getString("type")) {
                "user" -> ws.send(
                    JSONObject().put("type", "tool_call").put("id", "t1").put("name", "call_contact")
                        .put("input", JSONObject().put("ref", "c9")).toString(),
                )
                "tool_result" -> ws.reply(frame.getBoolean("is_error").toString())
            }
        }
        val brain = brain()
        brain.start()

        assertEquals("true", brain.respond("kimgadir qo'ng'iroq qil"))
        assertTrue(device.launched.isEmpty())
        brain.end()
    }

    @Test
    fun `an error from the server becomes a spoken error`() {
        serve { ws, frame ->
            if (frame.getString("type") == "user") {
                ws.send(JSONObject().put("type", "error").put("code", "limit").put("message", "Obuna limiti tugagan.").toString())
            }
        }
        val brain = brain()
        brain.start()
        assertEquals("Obuna limiti tugagan.", failure { brain.respond("salom") })
        brain.end()
    }

    @Test
    fun `a rejected token is reported`() {
        server.enqueue(MockResponse().setResponseCode(403))
        val brain = brain()
        brain.start()
        assertEquals("Server tokenni qabul qilmadi.", failure { brain.respond("salom") })
    }

    @Test
    fun `an unreachable server is reported`() {
        val brain = brain()
        server.shutdown()
        brain.start()
        assertEquals("Serverga ulanib bo'lmadi.", failure { brain.respond("salom") })
    }

    @Test
    fun `a server that never answers times out`() {
        serve { _, _ -> }
        val brain = brain(timeoutMs = 300)
        brain.start()
        assertEquals("Server javob bermadi.", failure { brain.respond("salom") })
        brain.end()
    }

    @Test
    fun `respond without a session is an error`() {
        assertEquals("Server bilan aloqa yo'q.", failure { brain().respond("salom") })
    }
}

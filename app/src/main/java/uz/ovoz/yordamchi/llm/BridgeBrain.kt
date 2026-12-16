package uz.ovoz.yordamchi.llm

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import uz.ovoz.yordamchi.UserFacingException
import uz.ovoz.yordamchi.tools.ToolExecutor
import java.util.concurrent.TimeUnit

/** The thinking part of the assistant, wherever it runs. */
interface Brain {
    /** Begins a new conversation. Returns at once; any connecting happens in the background. */
    fun start()

    /** Sends what the user said and returns the text to speak back. */
    suspend fun respond(userText: String): String

    fun end()
}

/**
 * Talks to our own bridge server over a WebSocket. The server runs Claude Code on a Claude
 * subscription and hands Claude this phone's tools over MCP; no API key lives on the phone.
 *
 * Phone -> server: hello {tools}, session_start, user {text}, tool_result {id, text, is_error}, session_end
 * Server -> phone: tool_call {id, name, input}, reply {text}, error {code, message}
 */
class BridgeBrain(
    private val url: String,
    private val token: String,
    private val tools: ToolExecutor,
    private val turnTimeoutMs: Long = 90_000,
) : Brain {

    private sealed interface Frame {
        class Message(val json: JSONObject) : Frame
        class Closed(val spoken: String) : Frame
    }

    private class Connection(val socket: WebSocket, val frames: Channel<Frame>)

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var connection: Connection? = null

    override fun start() {
        end()
        val frames = Channel<Frame>(Channel.UNLIMITED)
        val request = try {
            Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        } catch (e: IllegalArgumentException) {
            throw UserFacingException("Server manzili noto'g'ri yozilgan.", e)
        }
        val socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = try {
                    Frame.Message(JSONObject(text))
                } catch (e: JSONException) {
                    Frame.Closed("Serverdan tushunarsiz javob keldi.")
                }
                frames.trySend(frame)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                frames.trySend(Frame.Closed("Server bilan aloqa uzildi."))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val spoken = when (response?.code) {
                    401, 403 -> "Server tokenni qabul qilmadi."
                    null -> "Serverga ulanib bo'lmadi."
                    else -> "Server xato qaytardi, kod ${response.code}."
                }
                frames.trySend(Frame.Closed(spoken))
            }
        })
        // OkHttp queues these until the socket opens, so they always precede the first utterance.
        // Starting the session now lets the server warm Claude up while the user is still talking.
        socket.send(hello())
        socket.send(JSONObject().put("type", "session_start").toString())
        connection = Connection(socket, frames)
    }

    private fun hello(): String {
        val specs = JSONArray()
        for (spec in tools.specs) {
            specs.put(
                JSONObject()
                    .put("name", spec.name)
                    .put("description", spec.description)
                    .put("params", JSONObject(spec.params)),
            )
        }
        return JSONObject().put("type", "hello").put("tools", specs).toString()
    }

    override suspend fun respond(userText: String): String {
        val current = connection ?: throw UserFacingException("Server bilan aloqa yo'q.")
        current.socket.send(JSONObject().put("type", "user").put("text", userText).toString())

        val reply = withTimeoutOrNull(turnTimeoutMs) {
            var text: String? = null
            while (text == null) {
                val json = when (val frame = current.frames.receive()) {
                    is Frame.Closed -> throw UserFacingException(frame.spoken)
                    is Frame.Message -> frame.json
                }
                when (json.optString("type")) {
                    "tool_call" -> runTool(current, json)
                    "reply" -> text = json.optString("text").trim().ifEmpty { "Tayyor." }
                    "error" -> throw UserFacingException(json.optString("message").ifEmpty { "Serverda xato yuz berdi." })
                }
            }
            text
        }
        return reply ?: throw UserFacingException("Server javob bermadi.")
    }

    private suspend fun runTool(current: Connection, call: JSONObject) {
        val input = call.optJSONObject("input") ?: JSONObject()
        val arguments = input.keys().asSequence().associateWith { input.opt(it) }
        val result = tools.execute(call.optString("name"), arguments)
        current.socket.send(
            JSONObject()
                .put("type", "tool_result")
                .put("id", call.optString("id"))
                .put("text", result.text)
                .put("is_error", result.isError)
                .toString(),
        )
    }

    override fun end() {
        val current = connection ?: return
        connection = null
        current.socket.send(JSONObject().put("type", "session_end").toString())
        current.socket.close(1000, null)
        current.frames.close()
    }
}

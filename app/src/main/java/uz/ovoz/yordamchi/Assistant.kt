package uz.ovoz.yordamchi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import uz.ovoz.yordamchi.llm.Brain
import uz.ovoz.yordamchi.messages.MessageInbox
import uz.ovoz.yordamchi.speech.AudioFocus
import uz.ovoz.yordamchi.speech.Speaker
import uz.ovoz.yordamchi.speech.SpeechToText
import uz.ovoz.yordamchi.tools.ToolExecutor

/**
 * One voice session: listen -> think -> speak, repeated until an action takes over the
 * screen or the user goes quiet.
 */
class Assistant(
    private val scope: CoroutineScope,
    private val stt: SpeechToText,
    private val speaker: Speaker,
    private val brain: Brain,
    private val tools: ToolExecutor,
    private val focus: AudioFocus,
    private val inbox: MessageInbox,
    private val onEvent: (Event) -> Unit,
) {
    sealed interface Event {
        data object Idle : Event
        data object Listening : Event
        data class Heard(val text: String) : Event
        data object Thinking : Event
        data class Said(val text: String) : Event
        data class Failed(val text: String) : Event
    }

    private var job: Job? = null

    val isActive: Boolean get() = job?.isActive == true

    fun start() {
        if (isActive) return
        job = scope.launch { run() }
    }

    fun stop() {
        job?.cancel()
        speaker.stop()
    }

    private suspend fun run() {
        tools.reset()
        var launch: (() -> Unit)? = null
        inbox.paused = true // message announcements wait until the session is over
        focus.request()
        try {
            brain.start()
            var turns = 0
            while (launch == null && turns < MAX_TURNS) {
                onEvent(Event.Listening)
                val heard = stt.listen()
                if (heard.isNullOrBlank()) {
                    if (turns == 0) say("Eshitmadim.")
                    break
                }
                turns++
                onEvent(Event.Heard(heard))
                tools.onUserTurn()

                onEvent(Event.Thinking)
                say(brain.respond(heard))
                // What the phone must say itself, such as incoming messages the model never sees.
                tools.takePendingSpeech().forEach { say(it) }
                launch = tools.takePendingLaunch()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val text = (e as? UserFacingException)?.message ?: "Kutilmagan xato yuz berdi."
            onEvent(Event.Failed(if (e is UserFacingException) text else "$text (${e.javaClass.simpleName}: ${e.message})"))
            speaker.speak(text)
        } finally {
            brain.end()
            focus.abandon()
            inbox.paused = false
            onEvent(Event.Idle)
        }
        // Started last, after the reply has been spoken and audio focus is released.
        launch?.invoke()
    }

    private suspend fun say(text: String) {
        onEvent(Event.Said(text))
        speaker.speak(text)
    }

    private companion object {
        const val MAX_TURNS = 12
    }
}

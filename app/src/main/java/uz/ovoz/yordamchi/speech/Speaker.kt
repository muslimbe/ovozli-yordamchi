package uz.ovoz.yordamchi.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uz.ovoz.yordamchi.BuildConfig
import uz.ovoz.yordamchi.text.UzText
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/** Swap the implementation here once an Uzbek TTS has been chosen. */
interface Speaker {
    val description: String

    /** Speaks the text and returns when it has finished playing. */
    suspend fun speak(text: String)
    fun stop()
    fun release()
}

/**
 * The phone's own TTS engine. Uses an Uzbek voice when the engine has one; otherwise falls
 * back to a Russian voice reading a Cyrillic approximation of the text.
 */
class AndroidTts(context: Context) : Speaker {

    private enum class Voice { UZBEK, RUSSIAN, DEFAULT }

    private val ready = CompletableDeferred<Boolean>()
    private val waiting = ConcurrentHashMap<String, CancellableContinuation<Unit>>()
    private var voice = Voice.DEFAULT
    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context.applicationContext) { status -> onInit(status) }
    }

    override val description: String
        get() = when {
            !ready.isCompleted -> "TTS: yuklanmoqda"
            voice == Voice.UZBEK -> "TTS: telefon (o'zbekcha ovoz)"
            voice == Voice.RUSSIAN -> "TTS: telefon (o'zbekcha ovoz yo'q, ruscha ovoz bilan)"
            else -> "TTS: telefon (o'zbekcha ovoz yo'q)"
        }

    private fun onInit(status: Int) {
        // On failure the callback can run inside the constructor, before `tts` is assigned.
        if (status != TextToSpeech.SUCCESS) {
            ready.complete(false)
            return
        }
        voice = when {
            tts.setLanguage(Locale("uz", "UZ")) >= TextToSpeech.LANG_AVAILABLE -> Voice.UZBEK
            tts.setLanguage(Locale("ru", "RU")) >= TextToSpeech.LANG_AVAILABLE -> Voice.RUSSIAN
            else -> Voice.DEFAULT
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit
            override fun onDone(utteranceId: String) = finished(utteranceId)

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String) = finished(utteranceId)
            override fun onError(utteranceId: String, errorCode: Int) = finished(utteranceId)
            override fun onStop(utteranceId: String, interrupted: Boolean) = finished(utteranceId)
        })
        ready.complete(true)
    }

    private fun finished(utteranceId: String) {
        waiting.remove(utteranceId)?.resume(Unit)
    }

    override suspend fun speak(text: String) {
        if (!ready.await()) return
        val spoken = if (voice == Voice.RUSSIAN) UzText.toCyrillicForRussianVoice(text) else text
        suspendCancellableCoroutine { cont ->
            val id = UUID.randomUUID().toString()
            waiting[id] = cont
            cont.invokeOnCancellation {
                waiting.remove(id)
                tts.stop()
            }
            if (tts.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) {
                finished(id)
            }
        }
    }

    override fun stop() {
        if (ready.isCompleted && ready.getCompleted()) tts.stop()
    }

    override fun release() {
        if (ready.isCompleted && ready.getCompleted()) tts.shutdown()
    }
}

/** Azure neural Uzbek voice. Falls back to [fallback] when the request fails. */
class AzureTts(
    private val context: Context,
    private val key: String,
    private val region: String,
    private val voice: String,
    private val fallback: Speaker,
) : Speaker {

    @Volatile
    private var player: MediaPlayer? = null

    override val description: String get() = "TTS: Azure ($voice)"

    override suspend fun speak(text: String) {
        val audio = try {
            withContext(Dispatchers.IO) { synthesize(text) }
        } catch (e: IOException) {
            null
        }
        if (audio == null) {
            fallback.speak(text)
            return
        }
        try {
            play(audio)
        } finally {
            audio.delete()
        }
    }

    private fun synthesize(text: String): File {
        val ssml = "<speak version='1.0' xml:lang='uz-UZ'><voice name='${escape(voice)}'>${escape(text)}</voice></speak>"
        val conn = URL("https://$region.tts.speech.microsoft.com/cognitiveservices/v1").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 5_000
            conn.readTimeout = 15_000
            conn.doOutput = true
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key)
            conn.setRequestProperty("Content-Type", "application/ssml+xml")
            conn.setRequestProperty("X-Microsoft-OutputFormat", "audio-24khz-48kbitrate-mono-mp3")
            conn.setRequestProperty("User-Agent", "ovozli-yordamchi")
            conn.outputStream.use { it.write(ssml.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) throw IOException("Azure TTS HTTP ${conn.responseCode}")
            val file = File.createTempFile("tts", ".mp3", context.cacheDir)
            conn.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
            return file
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun play(file: File) = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val mp = MediaPlayer()
            player = mp
            fun done() {
                if (player === mp) player = null
                runCatching { mp.release() }
                if (cont.isActive) cont.resume(Unit)
            }
            mp.setOnCompletionListener { done() }
            mp.setOnErrorListener { _, _, _ -> done(); true }
            cont.invokeOnCancellation { runCatching { mp.release() } }
            try {
                mp.setDataSource(file.absolutePath)
                mp.prepare()
                mp.start()
            } catch (e: Exception) {
                done()
            }
        }
    }

    override fun stop() {
        player?.let { runCatching { it.stop() } }
        fallback.stop()
    }

    override fun release() {
        player?.let { runCatching { it.release() } }
        player = null
        fallback.release()
    }

    private fun escape(text: String) = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}

/** The voice configured for this build: Azure when its key is set, otherwise the phone's own. */
fun createSpeaker(context: Context): Speaker {
    val phoneVoice = AndroidTts(context)
    return if (BuildConfig.AZURE_SPEECH_KEY.isNotBlank() && BuildConfig.AZURE_SPEECH_REGION.isNotBlank()) {
        AzureTts(context.applicationContext, BuildConfig.AZURE_SPEECH_KEY, BuildConfig.AZURE_SPEECH_REGION, BuildConfig.AZURE_TTS_VOICE, phoneVoice)
    } else {
        phoneVoice
    }
}

/**
 * Holds audio focus while the assistant listens and speaks. The default gain pauses music
 * for a whole voice session; AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK only lowers it.
 */
class AudioFocus(context: Context, gain: Int = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT) {

    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val request = AudioFocusRequest.Builder(gain)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .build()

    fun request() {
        manager.requestAudioFocus(request)
    }

    fun abandon() {
        manager.abandonAudioFocusRequest(request)
    }
}

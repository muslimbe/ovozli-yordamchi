package uz.ovoz.yordamchi.speech

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import uz.ovoz.yordamchi.UserFacingException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Swap the implementation here once a cloud Uzbek STT has been chosen. */
interface SpeechToText {
    /** Listens for one utterance. Returns null when nothing was heard. */
    suspend fun listen(): String?
}

/** The phone's built-in recognizer (Google's when installed), asked for Uzbek. */
class AndroidStt(
    private val context: Context,
    private val onPartial: (String) -> Unit = {},
) : SpeechToText {

    private val main = Handler(Looper.getMainLooper())

    val description: String get() = if (googleRecognizer() != null) "STT: Google (uz-UZ)" else "STT: telefon (uz-UZ)"

    override suspend fun listen(): String? = withContext(Dispatchers.Main.immediate) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            throw UserFacingException("Telefonda nutqni tanish xizmati topilmadi.")
        }
        suspendCancellableCoroutine { cont ->
            val google = googleRecognizer()
            val recognizer = if (google != null) {
                SpeechRecognizer.createSpeechRecognizer(context, google)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
            var finished = false
            fun finish(deliver: () -> Unit) {
                if (finished) return
                finished = true
                recognizer.destroy()
                deliver()
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: Bundle) {
                    val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    finish { cont.resume(text) }
                }

                override fun onError(error: Int) = finish {
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> cont.resume(null)
                        else -> cont.resumeWithException(UserFacingException(errorText(error)))
                    }
                }

                override fun onPartialResults(partialResults: Bundle) {
                    partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()?.takeIf { it.isNotBlank() }?.let(onPartial)
                }

                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            recognizer.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, LANGUAGE)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1),
            )

            // SpeechRecognizer may only be touched on the main thread.
            cont.invokeOnCancellation { main.post { finish { } } }
        }
    }

    private fun googleRecognizer(): ComponentName? = try {
        context.packageManager.getPackageInfo(GOOGLE_APP, 0)
        ComponentName(GOOGLE_APP, "com.google.android.voicesearch.serviceapi.GoogleRecognitionService")
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    private fun errorText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER ->
            "Internet bilan muammo, nutqni tanib bo'lmadi."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Mikrofonga ruxsat berilmagan."
        // ERROR_LANGUAGE_NOT_SUPPORTED and ERROR_LANGUAGE_UNAVAILABLE (constants exist from API 31)
        12, 13 ->
            "Telefondagi nutqni tanish xizmati o'zbek tilini qo'llamaydi."
        else ->
            "Nutqni tanishda xato, kod $code."
    }

    private companion object {
        const val LANGUAGE = "uz-UZ"
        const val GOOGLE_APP = "com.google.android.googlequicksearchbox"
    }
}

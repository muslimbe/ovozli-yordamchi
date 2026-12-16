package uz.ovoz.yordamchi

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import uz.ovoz.yordamchi.Assistant.Event
import uz.ovoz.yordamchi.device.AndroidDevice
import uz.ovoz.yordamchi.device.AndroidPlaceStore
import uz.ovoz.yordamchi.llm.BridgeBrain
import uz.ovoz.yordamchi.messages.MessageInbox
import uz.ovoz.yordamchi.messages.MessageListener
import uz.ovoz.yordamchi.speech.AndroidStt
import uz.ovoz.yordamchi.speech.AudioFocus
import uz.ovoz.yordamchi.speech.Speaker
import uz.ovoz.yordamchi.speech.createSpeaker
import uz.ovoz.yordamchi.tools.ToolExecutor

class MainActivity : Activity() {

    private val scope = MainScope()
    private var assistant: Assistant? = null
    private var speaker: Speaker? = null
    private var stt: AndroidStt? = null

    private lateinit var status: TextView
    private lateinit var engines: TextView
    private lateinit var log: TextView
    private lateinit var scroll: ScrollView
    private lateinit var button: Button
    private lateinit var announce: CheckBox
    private lateinit var grantAccess: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        engines = findViewById(R.id.engines)
        log = findViewById(R.id.log)
        scroll = findViewById(R.id.scroll)
        button = findViewById(R.id.button)
        announce = findViewById(R.id.announce)
        grantAccess = findViewById(R.id.grant_access)

        button.setOnClickListener { toggle() }
        announce.isChecked = MessageListener.announcementsEnabled(this)
        announce.setOnCheckedChangeListener { _, checked -> MessageListener.setAnnouncementsEnabled(this, checked) }
        grantAccess.setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }

        if (BuildConfig.BRIDGE_URL.isBlank() || BuildConfig.BRIDGE_TOKEN.isBlank()) {
            status.setText(R.string.no_bridge)
            button.isEnabled = false
            return
        }
        buildAssistant()

        val missing = PERMISSIONS.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_PERMISSIONS)
        } else if (isVoiceTrigger(intent)) {
            startSession()
        }
    }

    /** Lets the assistant be used without unlocking; what it may do while locked is limited in ToolExecutor. */
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
    }

    private fun buildAssistant() {
        val recognizer = AndroidStt(this) { partial -> status.text = partial }
        val voice = createSpeaker(this)
        val inbox = MessageInbox.shared
        val tools = ToolExecutor(AndroidDevice(this, BuildConfig.YOUTUBE_API_KEY), inbox, AndroidPlaceStore(this))
        val brain = BridgeBrain(BuildConfig.BRIDGE_URL, BuildConfig.BRIDGE_TOKEN, tools)

        stt = recognizer
        speaker = voice
        assistant = Assistant(scope, recognizer, voice, brain, tools, AudioFocus(this), inbox, ::onEvent)
        showEngines()
    }

    private fun showEngines() {
        val server = Uri.parse(BuildConfig.BRIDGE_URL).host ?: "?"
        engines.text = listOfNotNull(stt?.description, speaker?.description, "Server: $server")
            .joinToString("  ·  ")
    }

    override fun onResume() {
        super.onResume()
        // Notification access is granted in system settings, so re-check when we come back.
        grantAccess.visibility = if (MessageListener.hasAccess(this)) View.GONE else View.VISIBLE
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isVoiceTrigger(intent)) startSession()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS && isVoiceTrigger(intent)) startSession()
    }

    /**
     * Launched as the phone's assistant, or from a headset / steering-wheel voice button
     * (VOICE_SEARCH_HANDS_FREE is what that button sends while the screen is off or locked).
     */
    private fun isVoiceTrigger(intent: Intent?) = intent?.action in VOICE_TRIGGERS

    private fun toggle() {
        val current = assistant ?: return
        if (current.isActive) current.stop() else startSession()
    }

    private fun startSession() {
        val current = assistant ?: return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.setText(R.string.no_mic_permission)
            return
        }
        current.start()
    }

    private fun onEvent(event: Event) {
        when (event) {
            Event.Idle -> {
                status.setText(R.string.status_idle)
                button.setText(R.string.btn_start)
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                showEngines()
            }
            Event.Listening -> {
                status.setText(R.string.status_listening)
                button.setText(R.string.btn_stop)
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            is Event.Heard -> appendLog(getString(R.string.log_you, event.text))
            Event.Thinking -> status.setText(R.string.status_thinking)
            is Event.Said -> {
                status.setText(R.string.status_speaking)
                appendLog(getString(R.string.log_assistant, event.text))
            }
            is Event.Failed -> appendLog(getString(R.string.log_error, event.text))
        }
    }

    private fun appendLog(line: String) {
        log.append(line + "\n")
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onStop() {
        super.onStop()
        assistant?.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        assistant?.stop()
        scope.cancel()
        speaker?.release()
    }

    private companion object {
        const val REQUEST_PERMISSIONS = 1
        val PERMISSIONS = arrayOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.ACCESS_FINE_LOCATION,
        )
        val VOICE_TRIGGERS = setOf(
            Intent.ACTION_ASSIST,
            Intent.ACTION_VOICE_COMMAND,
            RecognizerIntent.ACTION_VOICE_SEARCH_HANDS_FREE,
        )
    }
}

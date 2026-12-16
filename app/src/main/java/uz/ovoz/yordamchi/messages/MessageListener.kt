package uz.ovoz.yordamchi.messages

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uz.ovoz.yordamchi.speech.AudioFocus
import uz.ovoz.yordamchi.speech.Speaker
import uz.ovoz.yordamchi.speech.createSpeaker

/**
 * Sees message notifications (SMS, Telegram, WhatsApp), keeps them in [MessageInbox.shared]
 * and, when the user has switched it on, reads each new one aloud.
 */
class MessageListener : NotificationListenerService() {

    private val scope = MainScope()
    private val speaking = Mutex()
    private var speaker: Speaker? = null
    private lateinit var focus: AudioFocus

    override fun onCreate() {
        super.onCreate()
        focus = AudioFocus(this, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val message = parse(this, sbn) ?: return
        val inbox = MessageInbox.shared
        if (!inbox.add(message)) return
        if (!announcementsEnabled(this)) return
        scope.launch { announce(message) }
    }

    private suspend fun announce(message: IncomingMessage) = speaking.withLock {
        // Left unread during a voice session or a call; the user can ask for it afterwards.
        if (MessageInbox.shared.paused || inCall()) return@withLock
        val voice = speaker ?: createSpeaker(applicationContext).also { speaker = it }
        focus.request()
        try {
            voice.speak(MessageInbox.spoken(message))
            MessageInbox.shared.markRead(listOf(message))
        } finally {
            focus.abandon()
        }
    }

    private fun inCall(): Boolean {
        val mode = (getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE
    }

    override fun onDestroy() {
        scope.cancel()
        speaker?.release()
        speaker = null
        super.onDestroy()
    }

    companion object {
        private const val PREFS = "settings"
        private const val KEY_ANNOUNCE = "announce_messages"

        private val messagingApps = mapOf(
            "org.telegram.messenger" to "Telegram",
            "org.telegram.messenger.web" to "Telegram",
            "org.thunderdog.challegram" to "Telegram",
            "com.whatsapp" to "WhatsApp",
            "com.whatsapp.w4b" to "WhatsApp",
            "com.samsung.android.messaging" to "SMS",
            "com.google.android.apps.messaging" to "SMS",
        )

        fun announcementsEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ANNOUNCE, false)

        fun setAnnouncementsEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ANNOUNCE, enabled).apply()
        }

        /** True when the user has granted this app notification access in system settings. */
        fun hasAccess(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            val me = ComponentName(context, MessageListener::class.java)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }

        /** Turns a notification into a message, or null when it is not an incoming message. */
        fun parse(context: Context, sbn: StatusBarNotification): IncomingMessage? {
            val app = messagingApps[sbn.packageName]
                ?: if (sbn.packageName == Telephony.Sms.getDefaultSmsPackage(context)) "SMS" else return null
            val notification = sbn.notification
            if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 || sbn.isOngoing) return null

            val extras = notification.extras
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            val conversation = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()

            // Chat apps list the conversation's messages; the newest is last.
            val newest = extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.lastOrNull() as? Bundle
            val person = newest?.getCharSequence("sender")?.toString()
            if (newest != null && person == null && !newest.containsKey("sender_person")) {
                return null // no sender: it is the user's own reply
            }

            val text = (newest?.getCharSequence("text") ?: extras.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()?.trim()
            if (text.isNullOrEmpty()) return null

            val chat = conversation ?: title
            val sender = when {
                person != null && chat != null && chat != person -> "$chat, $person"
                else -> person ?: chat ?: "Noma'lum"
            }
            return IncomingMessage(app, clean(sender), text, newest?.getLong("time") ?: 0)
        }

        // Sender names are written by other people: keep them short and on one line.
        private fun clean(name: String) = name.replace(Regex("\\s+"), " ").trim().take(60)
    }
}

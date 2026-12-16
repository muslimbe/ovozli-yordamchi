package uz.ovoz.yordamchi.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.provider.AlarmClock
import android.provider.CallLog
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.telephony.SmsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import uz.ovoz.yordamchi.messages.MessageListener
import uz.ovoz.yordamchi.tools.Contact
import uz.ovoz.yordamchi.tools.ContactMatcher
import uz.ovoz.yordamchi.tools.Device
import uz.ovoz.yordamchi.tools.GeoPoint
import uz.ovoz.yordamchi.tools.MissedCall
import uz.ovoz.yordamchi.tools.Prepared
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Phone actions: contacts, calls, SMS, Yandex Navigator and YouTube. */
class AndroidDevice(private val activity: Activity, private val youtubeApiKey: String) : Device {

    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    private val audio = activity.getSystemService(AudioManager::class.java)
    private var cachedContacts: List<Contact>? = null

    override suspend fun contacts(): List<Contact> {
        cachedContacts?.let { return it }
        if (!granted(Manifest.permission.READ_CONTACTS)) return emptyList()
        return withContext(Dispatchers.IO) { loadContacts() }.also { cachedContacts = it }
    }

    /** One entry per contact; the primary number wins, otherwise the first one. */
    private fun loadContacts(): List<Contact> {
        val byId = LinkedHashMap<Long, Contact>()
        activity.contentResolver.query(
            Phone.CONTENT_URI,
            arrayOf(Phone.CONTACT_ID, Phone.DISPLAY_NAME, Phone.NUMBER),
            null,
            null,
            "${Phone.IS_SUPER_PRIMARY} DESC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: continue
                val number = cursor.getString(2) ?: continue
                byId.getOrPut(id) { Contact(id, name, number) }
            }
        }
        return byId.values.toList()
    }

    override suspend fun sendSms(number: String, text: String) {
        check(granted(Manifest.permission.SEND_SMS)) { "SEND_SMS permission is not granted" }
        @Suppress("DEPRECATION")
        val sms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            activity.getSystemService(SmsManager::class.java)
        } else {
            SmsManager.getDefault()
        }
        sms.sendMultipartTextMessage(number, null, sms.divideMessage(text), null, null)
    }

    override fun prepareCall(number: String): Prepared {
        if (!granted(Manifest.permission.CALL_PHONE)) {
            return Prepared("cannot start, the CALL_PHONE permission is not granted.", null)
        }
        // The phone app shows a call over the lock screen by itself, so no unlock is needed.
        val intent = Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null))
        return Prepared("queued, it starts right after your reply.") { activity.startActivity(intent) }
    }

    override fun isLocked(): Boolean = keyguard.isDeviceLocked

    override fun canReadMessages(): Boolean = MessageListener.hasAccess(activity)

    /** Opens another app; on a locked phone the system asks the user to unlock first. */
    private fun startUnlocked(intent: Intent) {
        if (!keyguard.isKeyguardLocked) {
            activity.startActivity(intent)
            return
        }
        keyguard.requestDismissKeyguard(activity, object : KeyguardManager.KeyguardDismissCallback() {
            override fun onDismissSucceeded() = activity.startActivity(intent)
        })
    }

    private fun lockedHint() =
        if (isLocked()) " The phone is locked: tell the user it opens once they unlock the phone." else ""

    override suspend fun prepareNavigation(destination: String, point: GeoPoint?): Prepared {
        val target = point ?: withContext(Dispatchers.IO) { geocode(destination) }
        return navigation(destination, target?.let { it.lat to it.lon })
    }

    private fun navigation(destination: String, point: Pair<Double, Double>?): Prepared {
        val uri = if (point != null) {
            "yandexnavi://build_route_on_map?lat_to=${point.first}&lon_to=${point.second}"
        } else {
            "yandexnavi://map_search?text=${encode(destination)}"
        }
        val navi = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(YANDEX_NAVI)
        if (navi.resolveActivity(activity.packageManager) == null) {
            return Prepared("Yandex Navigator is not installed on the phone.", null)
        }
        val summary = if (point != null) {
            "Route to \"$destination\" is queued in Yandex Navigator."
        } else {
            "The exact place was not found. Yandex Navigator will open with search results for " +
                "\"$destination\"; tell the user they have to pick the place on the screen."
        }
        return Prepared(summary + lockedHint()) { startUnlocked(navi) }
    }

    /** Looks the place up inside Uzbekistan. Null when it is not found or there is no network. */
    private fun geocode(place: String): GeoPoint? {
        if (!Geocoder.isPresent()) return null
        return try {
            @Suppress("DEPRECATION")
            Geocoder(activity, Locale("uz", "UZ"))
                .getFromLocationName(place, 1, 37.0, 55.9, 45.7, 73.3)
                ?.firstOrNull()
                ?.let { GeoPoint(it.latitude, it.longitude) }
        } catch (e: IOException) {
            null
        }
    }

    @SuppressLint("MissingPermission") // checked just below
    override suspend fun currentLocation(): GeoPoint? {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION) && !granted(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            return null
        }
        val manager = activity.getSystemService(LocationManager::class.java)
        val providers = manager.getProviders(true)

        // A recent fix is good enough for "save this place" and saves a wait for GPS.
        val recent = providers.mapNotNull { manager.getLastKnownLocation(it) }
            .filter { System.currentTimeMillis() - it.time < 2 * 60_000 }
            .minByOrNull { it.accuracy }
        if (recent != null) return GeoPoint(recent.latitude, recent.longitude)

        val provider = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).firstOrNull { it in providers }
            ?: return null
        return withTimeoutOrNull(LOCATION_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                // Every method is written out: on Android 10 the interface has no defaults.
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (cont.isActive) cont.resume(GeoPoint(location.latitude, location.longitude))
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }
                @Suppress("DEPRECATION")
                manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                cont.invokeOnCancellation { manager.removeUpdates(listener) }
            }
        }
    }

    override fun prepareAlarm(hour: Int, minute: Int): Prepared {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (intent.resolveActivity(activity.packageManager) == null) {
            return Prepared("There is no clock app on the phone that can set an alarm.", null)
        }
        val time = "%02d:%02d".format(hour, minute)
        return Prepared("Alarm for $time is queued; it is set right after your reply.") { activity.startActivity(intent) }
    }

    override fun prepareTimer(seconds: Int): Prepared {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (intent.resolveActivity(activity.packageManager) == null) {
            return Prepared("There is no clock app on the phone that can start a timer.", null)
        }
        return Prepared("A timer for $seconds seconds is queued; it starts right after your reply.") { activity.startActivity(intent) }
    }

    override suspend fun prepareOpenApp(name: String): Prepared {
        val pm = activity.packageManager
        val apps = withContext(Dispatchers.IO) {
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
                .filter { it.second != activity.packageName }
                .distinctBy { it.second }
        }
        val matches = ContactMatcher.rank(name, apps) { it.first }
        val best = matches.firstOrNull()
            ?: return Prepared("No installed app is called \"$name\".", null)
        if (!best.exact && matches.size > 1) {
            val names = matches.joinToString(", ") { it.item.first }
            return Prepared("Several apps look like \"$name\": $names. Ask the user which one.", null)
        }
        val intent = pm.getLaunchIntentForPackage(best.item.second)
            ?: return Prepared("\"${best.item.first}\" cannot be opened.", null)
        return Prepared("\"${best.item.first}\" is queued; it opens right after your reply." + lockedHint()) { startUnlocked(intent) }
    }

    override fun volumePercent(): Int {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100.0 / max).roundToInt()
    }

    override fun setVolumePercent(percent: Int) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (percent * max / 100.0).roundToInt(), 0)
    }

    override suspend fun missedCalls(): List<MissedCall>? {
        if (!granted(Manifest.permission.READ_CALL_LOG)) return null
        return withContext(Dispatchers.IO) {
            val since = System.currentTimeMillis() - MISSED_CALLS_WINDOW_MS
            val calls = mutableListOf<MissedCall>()
            activity.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE),
                "${CallLog.Calls.TYPE} = ? AND ${CallLog.Calls.DATE} > ?",
                arrayOf(CallLog.Calls.MISSED_TYPE.toString(), since.toString()),
                "${CallLog.Calls.DATE} DESC",
            )?.use { cursor ->
                while (cursor.moveToNext() && calls.size < 30) {
                    calls += MissedCall(
                        name = cursor.getString(1)?.takeIf { it.isNotBlank() },
                        number = cursor.getString(0).orEmpty(),
                        whenText = whenText(cursor.getLong(2)),
                    )
                }
            }
            calls
        }
    }

    /** "bugun 14:05", "kecha 09:30" or "avvalgi kuni 18:00". */
    private fun whenText(millis: Long): String {
        val zone = ZoneId.systemDefault()
        val moment = Instant.ofEpochMilli(millis).atZone(zone)
        val daysAgo = ChronoUnit.DAYS.between(moment.toLocalDate(), LocalDate.now(zone))
        val day = when (daysAgo) {
            0L -> "bugun"
            1L -> "kecha"
            else -> "avvalgi kuni"
        }
        return "$day %02d:%02d".format(moment.hour, moment.minute)
    }

    override suspend fun prepareMusic(query: String): Prepared {
        val youtubeInstalled = activity.packageManager.getLaunchIntentForPackage(YOUTUBE) != null
        val video = if (youtubeApiKey.isNotBlank()) withContext(Dispatchers.IO) { searchYoutube(query) } else null

        if (video != null) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=${video.first}"))
            if (youtubeInstalled) intent.setPackage(YOUTUBE)
            return Prepared("Queued on YouTube: \"${video.second}\"." + lockedHint()) { startUnlocked(intent) }
        }

        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${encode(query)}"))
        if (youtubeInstalled) intent.setPackage(YOUTUBE)
        return Prepared(
            "YouTube will open with search results for \"$query\". Playback does not start by " +
                "itself; tell the user they have to tap a video." + lockedHint(),
        ) { startUnlocked(intent) }
    }

    /** First video for the query as (videoId, title), or null on any failure. */
    private fun searchYoutube(query: String): Pair<String, String>? {
        val url = "https://www.googleapis.com/youtube/v3/search?part=snippet&type=video&maxResults=1" +
            "&q=${encode(query)}&key=${encode(youtubeApiKey)}"
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 5_000
            conn.readTimeout = 8_000
            try {
                if (conn.responseCode != 200) return null
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val item = JSONObject(body).optJSONArray("items")?.optJSONObject(0) ?: return null
                val id = item.optJSONObject("id")?.optString("videoId").orEmpty()
                val title = item.optJSONObject("snippet")?.optString("title").orEmpty()
                if (id.isEmpty()) null else id to title
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun granted(permission: String) =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    private companion object {
        const val LOCATION_TIMEOUT_MS = 12_000L
        const val MISSED_CALLS_WINDOW_MS = 2 * 24 * 60 * 60 * 1000L
        const val YANDEX_NAVI = "ru.yandex.yandexnavi"
        const val YOUTUBE = "com.google.android.youtube"
    }
}

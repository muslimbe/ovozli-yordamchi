package uz.ovoz.yordamchi

import uz.ovoz.yordamchi.tools.Contact
import uz.ovoz.yordamchi.tools.Device
import uz.ovoz.yordamchi.tools.GeoPoint
import uz.ovoz.yordamchi.tools.MissedCall
import uz.ovoz.yordamchi.tools.Prepared

/** A phone that only records what it was asked to do. */
class FakeDevice : Device {
    val sent = mutableListOf<Pair<String, String>>()
    val launched = mutableListOf<String>()
    var navigatorInstalled = true
    var locked = false
    var messageAccess = true
    var volume = 40
    var location: GeoPoint? = GeoPoint(41.3111, 69.2797)
    var missed: List<MissedCall>? = emptyList()
    var apps = listOf("Telegram", "YouTube")

    override fun isLocked() = locked

    override fun canReadMessages() = messageAccess

    override suspend fun contacts() = listOf(
        Contact(1, "Ali aka", "+998900000001"),
        Contact(2, "Vali", "+998900000002"),
    )

    override suspend fun sendSms(number: String, text: String) {
        sent += number to text
    }

    override fun prepareCall(number: String) = Prepared("queued.") { launched += "call:$number" }

    override suspend fun prepareNavigation(destination: String, point: GeoPoint?) = when {
        !navigatorInstalled -> Prepared("Navigator is not installed.", null)
        point != null -> Prepared("Route queued.") { launched += "nav:$destination@${point.lat},${point.lon}" }
        else -> Prepared("Route queued.") { launched += "nav:$destination" }
    }

    override suspend fun prepareMusic(query: String) = Prepared("Queued.") { launched += "music:$query" }

    override fun prepareAlarm(hour: Int, minute: Int) = Prepared("Alarm queued.") { launched += "alarm:$hour:$minute" }

    override fun prepareTimer(seconds: Int) = Prepared("Timer queued.") { launched += "timer:$seconds" }

    override suspend fun prepareOpenApp(name: String) =
        apps.firstOrNull { it.equals(name, ignoreCase = true) }
            ?.let { app -> Prepared("\"$app\" is queued.") { launched += "app:$app" } }
            ?: Prepared("No installed app is called \"$name\".", null)

    override fun volumePercent() = volume

    override fun setVolumePercent(percent: Int) {
        volume = percent
    }

    override suspend fun currentLocation() = location

    override suspend fun missedCalls() = missed
}

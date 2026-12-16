package uz.ovoz.yordamchi.device

import android.content.Context
import org.json.JSONException
import org.json.JSONObject
import uz.ovoz.yordamchi.tools.GeoPoint
import uz.ovoz.yordamchi.tools.PlaceStore
import uz.ovoz.yordamchi.tools.Places
import uz.ovoz.yordamchi.tools.SavedPlace

/** Saved places ("uy", "ish") kept on the phone in SharedPreferences. */
class AndroidPlaceStore(context: Context) : PlaceStore {

    private val prefs = context.applicationContext.getSharedPreferences("places", Context.MODE_PRIVATE)

    override fun all(): List<SavedPlace> = prefs.all.values.mapNotNull { stored ->
        try {
            val json = JSONObject(stored as? String ?: return@mapNotNull null)
            SavedPlace(
                name = json.getString("name"),
                point = if (json.has("lat")) GeoPoint(json.getDouble("lat"), json.getDouble("lon")) else null,
                address = json.optString("address").ifEmpty { null },
            )
        } catch (e: JSONException) {
            null
        }
    }.sortedBy { it.name }

    override fun save(place: SavedPlace) {
        val json = JSONObject().put("name", place.name)
        place.point?.let { json.put("lat", it.lat).put("lon", it.lon) }
        place.address?.let { json.put("address", it) }
        prefs.edit().putString(Places.key(place.name), json.toString()).apply()
    }
}

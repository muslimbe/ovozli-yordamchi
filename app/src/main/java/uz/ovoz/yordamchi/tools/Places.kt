package uz.ovoz.yordamchi.tools

import uz.ovoz.yordamchi.text.UzText

data class GeoPoint(val lat: Double, val lon: Double)

/** A place the user named, such as "uy" or "ish": exact coordinates or an address to look up. */
data class SavedPlace(val name: String, val point: GeoPoint? = null, val address: String? = null)

/** Where saved places are kept. On the phone this is SharedPreferences; in tests, memory. */
interface PlaceStore {
    fun all(): List<SavedPlace>
    fun save(place: SavedPlace)
}

class MemoryPlaceStore : PlaceStore {
    private val places = LinkedHashMap<String, SavedPlace>()
    override fun all(): List<SavedPlace> = places.values.toList()
    override fun save(place: SavedPlace) {
        places[Places.key(place.name)] = place
    }
}

object Places {
    /** Spelling-independent key of a place name: "Uy", "уй" and "uy" are the same place. */
    fun key(name: String): String = UzText.key(name)

    /** Finds a saved place by how the user referred to it: "uy", "uyga", "Ishxonaga". */
    fun find(spoken: String, places: List<SavedPlace>): SavedPlace? {
        val full = key(spoken)
        if (full.isEmpty()) return null
        val words = full.split(' ')
        // Place names are short ("uy", "ish"), and the result must equal a saved name anyway.
        val stripped = UzText.stripCaseSuffix(words.last(), minStem = 2)?.let { (words.dropLast(1) + it).joinToString(" ") }
        return places.firstOrNull { key(it.name) == full }
            ?: places.firstOrNull { stripped != null && key(it.name) == stripped }
    }
}

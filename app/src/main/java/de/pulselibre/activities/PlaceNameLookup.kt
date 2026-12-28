package de.pulselibre.activities

import android.content.Context
import androidx.annotation.WorkerThread
import de.pulselibre.R
import de.pulselibre.SpO2DisplaySettings
import de.pulselibre.positiontracking.PositionPoint
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale

/**
 * Owner decision 29.11.2026 (docs/product/MAP_INTERNET_EXCEPTION.md, second exception): an optional place name for an
 * activity ("Gehen im Forstenrieder Park", "Gehen zwischen Neuried und Forstenried") from the open OpenStreetMap
 * reverse geocoder Nominatim. Off by default; asked only when an activity is opened or shared, never in the background;
 * at most five positions (start to end) per activity, one request per second, result cached per activity.
 */
object PlaceNameLookup {
    private const val KEY_ENABLED = "place_names_enabled"
    private const val CACHE = "activity_places_v2" // v2 (29.11.): finer names, earlier results are asked again
    private const val HOST = "https://nominatim.openstreetmap.org/reverse"

    data class Place(val area: String?, val from: String?, val to: String?)

    fun isEnabled(context: Context) = context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
    fun setEnabled(context: Context, on: Boolean) =
        context.getSharedPreferences(SpO2DisplaySettings.STORE, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

    private fun cache(context: Context) = context.getSharedPreferences(CACHE, Context.MODE_PRIVATE)

    fun cached(context: Context, key: String): Place? = cache(context).getString(key, null)?.let { s ->
        runCatching { JSONObject(s).let { Place(it.optString("area").ifEmpty { null }, it.optString("from").ifEmpty { null }, it.optString("to").ifEmpty { null }) } }.getOrNull()
    }

    fun cached(context: Context, keys: List<String>): Place? = keys.firstNotNullOfOrNull { cached(context, it) }

    /** Cached place or a lookup; null when switched off, without a track or without network. */
    @WorkerThread
    fun resolve(context: Context, key: String, points: List<PositionPoint>): Place? = resolve(context, listOf(key), points)

    @WorkerThread
    fun resolve(context: Context, keys: List<String>, points: List<PositionPoint>): Place? {
        require(keys.isNotEmpty())
        if (!isEnabled(context) || points.size < 2) return null
        cached(context, keys)?.let { return it }
        val sorted = points.sortedBy { it.timeMs }
        val probes = listOf(0.0, 0.25, 0.5, 0.75, 1.0).map { sorted[((sorted.size - 1) * it).toInt()] }
        val answers = probes.mapIndexed { i, p -> if (i > 0) Thread.sleep(1100); query(context, p) ?: return null }
        val place = combine(answers)
        cache(context).edit().putString(keys.first(), JSONObject().put("area", place.area.orEmpty()).put("from", place.from.orEmpty()).put("to", place.to.orEmpty()).toString()).apply()
        return place
    }

    /** One answer: the named area the point lies in (park, forest, nature reserve) and the locality (district, village). */
    data class Answer(val area: String?, val locality: String?)

    private val areaTypes = setOf("park", "forest", "wood", "nature_reserve", "protected_area", "garden", "heath", "meadow", "recreation_ground", "common")

    internal fun parse(json: String): Answer {
        val o = JSONObject(json)
        val a = o.optJSONObject("address")
        val name = o.optString("name").ifEmpty { null }
        val area = name?.takeIf { o.optString("type") in areaTypes || o.optString("addresstype") in areaTypes }
            ?: a?.let { ad -> listOf("park", "leisure", "natural", "wood", "forest").firstNotNullOfOrNull { ad.optString(it).ifEmpty { null } } }
        // finest name first: "Fürstenried Ost" (neighbourhood) before "Forstenried" (suburb)
        val locality = a?.let { ad -> listOf("neighbourhood", "quarter", "suburb", "village", "hamlet", "town", "city_district", "city", "municipality").firstNotNullOfOrNull { ad.optString(it).ifEmpty { null } } }
        // unincorporated forests are delivered as "city" (Forstenrieder Park): a park/forest name counts as the area
        val namedArea = area ?: locality?.takeIf { l -> AREA_WORDS.any { l.substringAfterLast(' ').lowercase(Locale.GERMAN).endsWith(it) } }
        return Answer(namedArea, locality)
    }

    private val AREA_WORDS = listOf("park", "wald", "forst", "garten", "anlage", "heide", "lohe", "au", "aue", "wiese", "hain")

    internal fun combine(answers: List<Answer>): Place {
        val areas = answers.mapNotNull { it.area }
        if (areas.size >= 2 && areas.groupingBy { it }.eachCount().maxOf { it.value } >= 2) return Place(areas.groupingBy { it }.eachCount().maxBy { it.value }.key, null, null)
        val from = answers.first().locality; val to = answers.last().locality
        if (from != null && to != null && from != to) return Place(null, from, to)
        // round trip: the place most of the probes lie in (the turning point may be elsewhere than start/end)
        val most = answers.mapNotNull { it.locality }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        return Place(null, most ?: from ?: to, null)
    }

    /** "Gehen im Forstenrieder Park" / "Gehen zwischen Neuried und Forstenried" / "Gehen in Neuried". */
    fun title(context: Context, type: String, place: Place?): String = when {
        place?.area != null -> context.getString(R.string.place_title_area, type, areaPreposition(context, place.area), place.area)
        place?.from != null && place.to != null -> context.getString(R.string.place_title_between, type, place.from, place.to)
        place?.from != null -> context.getString(R.string.place_title_in, type, place.from)
        else -> type
    }

    private fun areaPreposition(context: Context, area: String): String {
        if (context.resources.configuration.locales[0].language != "de") return context.getString(R.string.place_prep_area)
        val last = area.substringAfterLast(' ').substringAfterLast('-').lowercase(Locale.GERMAN)
        return when {
            listOf("heide", "lohe", "au", "aue", "wiese", "anlage", "flur").any { last.endsWith(it) } -> "in der"
            else -> "im"
        }
    }

    @WorkerThread
    private fun query(context: Context, p: PositionPoint): Answer? = runCatching {
        val lang = context.resources.configuration.locales[0].language
        val url = java.net.URL("$HOST?format=jsonv2&zoom=17&addressdetails=1&lat=${"%.5f".format(Locale.ROOT, p.latitude)}" +
            "&lon=${"%.5f".format(Locale.ROOT, p.longitude)}&accept-language=${URLEncoder.encode(lang, "UTF-8")}")
        val c = url.openConnection() as javax.net.ssl.HttpsURLConnection
        try {
            c.connectTimeout = 8000; c.readTimeout = 8000
            // Nominatim usage policy: identify the application
            c.setRequestProperty("User-Agent", "PulseLibre/2 (open-source health app; github.com/jochenkunkel/pulselibre)")
            if (c.responseCode != 200) return null
            parse(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }.getOrNull()
}

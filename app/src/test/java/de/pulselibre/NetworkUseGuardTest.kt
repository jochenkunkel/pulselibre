package de.pulselibre

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Owner decision 28.11.2026 (#792, docs/product/MAP_INTERNET_EXCEPTION.md): the app has INTERNET only for the map tiles
 * of the activities tab. Every other part stays offline: no HTTP/socket code anywhere, map library and tile URLs only
 * in the single map file. A new network use needs a new owner decision and a change of this list.
 */
class NetworkUseGuardTest {
    private val mapFile = "MapTrackView.kt"
    private val networkApis = Regex("""\b(HttpURLConnection|HttpsURLConnection|URLConnection|java\.net\.URL|java\.net\.Socket|okhttp3|openConnection\(|DatagramSocket|WebView)\b""")
    /** Owner decision 29.11.2026: the optional place name (Nominatim) is the only HTTP code, in this one file. */
    private val placeFile = "PlaceNameLookup.kt"
    private val placeHost = Regex("""nominatim\.openstreetmap\.org""")
    private val mapUse = Regex("""\borg\.maplibre\b|tiles\.openfreemap\.org""")

    private fun sources(): List<File> {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    @Test fun noOtherNetworkCode() {
        val hits = sources().filter { it.name != placeFile }.flatMap { f -> f.readLines().mapIndexedNotNull { i, l ->
            val code = l.substringBefore("//")
            if (networkApis.containsMatchIn(code)) "${f.name}:${i + 1}: ${l.trim()}" else null } }
        assertTrue("Netzwerkcode außerhalb der Kartenausnahme:\n" + hits.joinToString("\n"), hits.isEmpty())
    }

    @Test fun mapLibraryOnlyInTheMapView() {
        val hits = sources().filter { it.name != mapFile }.flatMap { f -> f.readLines().mapIndexedNotNull { i, l ->
            if (mapUse.containsMatchIn(l)) "${f.name}:${i + 1}: ${l.trim()}" else null } }
        assertTrue("Karten-/Netzwerkzugriff außerhalb von $mapFile:\n" + hits.joinToString("\n"), hits.isEmpty())
    }

    @Test fun placeLookupOnlyInItsFileAndOffByDefault() {
        val hits = sources().filter { it.name != placeFile }.flatMap { f -> f.readLines().mapIndexedNotNull { i, l ->
            if (placeHost.containsMatchIn(l)) "${f.name}:${i + 1}: ${l.trim()}" else null } }
        assertTrue("Ortsabfrage außerhalb von $placeFile:\n" + hits.joinToString("\n"), hits.isEmpty())
        val src = sources().first { it.name == placeFile }.readText()
        assertTrue("Ortsnamen müssen standardmäßig aus sein", src.contains("getBoolean(KEY_ENABLED, false)"))
    }
}

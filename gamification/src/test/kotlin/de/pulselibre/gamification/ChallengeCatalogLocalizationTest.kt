package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** G8.6: every one of the 120 catalogue templates has complete localized titles, descriptions and categories. */
class ChallengeCatalogLocalizationTest {
    @Test
    fun all120TemplatesAreLocalizedInAllFourLanguages() {
        val languages = CatalogLanguage.entries
        assertEquals(listOf(CatalogLanguage.DE, CatalogLanguage.EN, CatalogLanguage.ES, CatalogLanguage.FR), languages)
        for (template in ChallengeCatalog.TEMPLATES) {
            for (language in languages) {
                val title = ChallengeCatalogLocalization.title(template.catalogNumber, language)
                val description = ChallengeCatalogLocalization.description(template.catalogNumber, language)
                assertTrue("$language title missing for ${template.catalogNumber}", !title.isNullOrBlank())
                assertTrue("$language description missing for ${template.catalogNumber}", !description.isNullOrBlank())
                assertTrue("$language description must contain title for ${template.catalogNumber}", description!!.contains(title!!))
                assertTrue("$language description needs localized period for ${template.catalogNumber}", description.contains("(") && description.endsWith(")"))
            }
            val de = ChallengeCatalogLocalization.title(template.catalogNumber, CatalogLanguage.DE)!!
            val en = ChallengeCatalogLocalization.title(template.catalogNumber, CatalogLanguage.EN)!!
            val es = ChallengeCatalogLocalization.title(template.catalogNumber, CatalogLanguage.ES)!!
            val fr = ChallengeCatalogLocalization.title(template.catalogNumber, CatalogLanguage.FR)!!
            assertEquals(template.title, de)
            assertFalse("EN title must be localized (${template.catalogNumber})", en == de)
            assertFalse("ES title must be localized (${template.catalogNumber})", es == de)
            assertFalse("FR title must be localized (${template.catalogNumber})", fr == de)
        }
    }

    @Test
    fun localizedDescriptionsUseLocalizedPeriodsAndCategories() {
        assertEquals("2 runs + 3 hikes/month (one month)", ChallengeCatalogLocalization.description(91, CatalogLanguage.EN))
        assertEquals("2 Läufe + 3 Wanderungen/Monat (ein Monat)", ChallengeCatalogLocalization.description(91, CatalogLanguage.DE))
        assertEquals("2 carreras + 3 caminatas/mes (un mes)", ChallengeCatalogLocalization.description(91, CatalogLanguage.ES))
        assertEquals("2 courses + 3 randonnées/mois (un mois)", ChallengeCatalogLocalization.description(91, CatalogLanguage.FR))
        assertEquals("Both weekend days active (a weekend)", ChallengeCatalogLocalization.description(104, CatalogLanguage.EN))
        assertEquals("2 Läufe + 3 Wanderungen/Monat", ChallengeCatalogLocalization.title(91, CatalogLanguage.DE))
        assertEquals("Active days", ChallengeCatalogLocalization.category("Aktive Tage", CatalogLanguage.EN))
        assertEquals("Días activos", ChallengeCatalogLocalization.category("Aktive Tage", CatalogLanguage.ES))
        assertEquals("Jours actifs", ChallengeCatalogLocalization.category("Aktive Tage", CatalogLanguage.FR))
        assertEquals("Aktive Tage", ChallengeCatalogLocalization.category("Aktive Tage", CatalogLanguage.DE))
        assertEquals("unknown category", ChallengeCatalogLocalization.category("unknown category", CatalogLanguage.EN))
        assertEquals(CatalogLanguage.DE, CatalogLanguage.from("de-DE"))
        assertEquals(CatalogLanguage.FR, CatalogLanguage.from("fr_CA"))
        assertEquals(CatalogLanguage.ES, CatalogLanguage.from("es"))
        assertEquals(CatalogLanguage.EN, CatalogLanguage.from("en-US"))
        assertEquals(CatalogLanguage.EN, CatalogLanguage.from("it"))
        assertEquals(CatalogLanguage.EN, CatalogLanguage.from(null))
    }

    @Test
    fun allTwelveCategoriesHaveAllFourLocalizedLabels() {
        val categories = ChallengeCatalog.TEMPLATES.map { it.category }.toSet()
        assertEquals(12, categories.size)
        for (category in categories) {
            val values = CatalogLanguage.entries.map { ChallengeCatalogLocalization.category(category, it) }
            assertTrue("blank category for $category", values.all { it.isNotBlank() })
            assertEquals(4, values.toSet().size)
        }
    }

    @Test
    fun missingTemplateNumberReturnsNull() {
        assertEquals(null, ChallengeCatalogLocalization.title(0, CatalogLanguage.EN))
        assertEquals(null, ChallengeCatalogLocalization.description(121, CatalogLanguage.FR))
    }
}

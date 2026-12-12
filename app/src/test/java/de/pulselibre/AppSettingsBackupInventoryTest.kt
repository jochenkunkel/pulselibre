package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Fails when a SharedPreferences store appears without an explicit portable/non-portable classification. */
class AppSettingsBackupInventoryTest {
    @Test fun everySourcePreferenceStoreHasAnExplicitBackupDisposition() {
        val sourceRoot = File("src/main/java")
        assertTrue("run from the app Gradle project directory", sourceRoot.isDirectory)
        val files = sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val constants = mutableMapOf<String, MutableSet<String>>()
        files.forEach { file ->
            Regex("(?:private\\s+)?const\\s+val\\s+(\\w+)\\s*=\\s*\"([^\"]+)\"")
                .findAll(file.readText()).forEach { match ->
                    constants.getOrPut(match.groupValues[1]) { mutableSetOf() } += match.groupValues[2]
                }
        }
        val discovered = mutableSetOf<String>()
        val unresolved = mutableSetOf<String>()
        files.filterNot { it.name == "AppSettingsBackup.kt" }.forEach { file ->
            Regex("getSharedPreferences\\(\\s*([^,\\)]+)").findAll(file.readText()).forEach { match ->
                val argument = match.groupValues[1].trim()
                val literal = Regex("\"([^\"]+)\"").matchEntire(argument)
                if (literal != null) {
                    discovered += literal.groupValues[1]
                } else {
                    val identifier = argument.substringAfterLast('.')
                    val resolved = constants[identifier].orEmpty()
                    if (resolved.isEmpty()) unresolved += "${file.relativeTo(sourceRoot).path}: $argument"
                    discovered += resolved
                }
            }
        }
        assertTrue("unresolved SharedPreferences store arguments: $unresolved", unresolved.isEmpty())
        val classified = AppSettingsBackup.STORES.toSet() + AppSettingsBackup.NON_PORTABLE_STORES
        assertEquals("unclassified preference stores", emptySet<String>(), discovered - classified)
        assertEquals("classified but no longer present stores", emptySet<String>(), classified - discovered)
    }

    /** #1149 regression: a new daily_backup status key aborted every manual backup until it was classified. */
    @Test fun everyDailyBackupPreferenceKeyIsPortableOrExcluded() {
        val prefs = File("src/main/java/de/pulselibre/DailyBackupPreferences.kt").readText()
        val backup = File("src/main/java/de/pulselibre/AppSettingsBackup.kt").readText()
        val keys = Regex("const\\s+val\\s+KEY_\\w+\\s*=\\s*\"([^\"]+)\"").findAll(prefs).map { it.groupValues[1] }.toList()
        assertTrue("no keys found", keys.size >= 10)
        val missing = keys.filterNot { backup.contains("\"$it\"") }
        assertEquals("daily_backup keys without backup disposition", emptyList<String>(), missing)
    }
}

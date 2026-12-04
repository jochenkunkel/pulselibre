package de.pulselibre

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** Fails when a SharedPreferences store appears without an explicit portable/non-portable classification. */
class AppSettingsBackupInventoryTest {
    @Test fun portableActivityDetectionKeysAndTypesMatchThePreferenceWriters() {
        val source = File("src/main/java/de/pulselibre/StepActivity.kt").readText()
        listOf("rest_below", "sport_above", "window_minutes").forEach { key ->
            assertTrue(source.contains("putInt(\"$key\""))
            assertTrue(AppSettingsBackup.isPortableKeyForTest("activity_detection", key))
            assertEquals("int", AppSettingsBackup.expectedTypeForTest("activity_detection", key))
        }
        assertFalse(AppSettingsBackup.isPortableKeyForTest("activity_detection", "unknown_runtime_key"))
    }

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
}

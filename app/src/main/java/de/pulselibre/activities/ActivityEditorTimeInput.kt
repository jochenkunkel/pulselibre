package de.pulselibre.activities

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * Strict, explicit local date/time input for the activity editor (#1419 AP2/AP13). Calendar-invalid and
 * DST-nonexistent local times are rejected; an ambiguous DST fall-back time deterministically resolves to the earlier
 * (larger offset, e.g. summer) instant and the dialog explains that rule.
 */
internal object ActivityEditorTimeInput {
    val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)

    fun parse(text: String, zone: ZoneId): Long? = try {
        val local = LocalDateTime.parse(text.trim(), FORMAT)
        val validOffsets = zone.rules.getValidOffsets(local)
        when {
            validOffsets.isEmpty() -> null // DST spring-forward gap: local time does not exist
            validOffsets.size > 1 -> {
                // DST fall-back overlap: deterministic earlier instant (larger UTC offset, e.g. CEST before CET).
                val earlierOffset = validOffsets.maxByOrNull { it.totalSeconds } ?: return null
                local.toInstant(earlierOffset).toEpochMilli()
            }
            else -> local.toInstant(validOffsets.single()).toEpochMilli()
        }
    } catch (_: Exception) {
        null
    }
}

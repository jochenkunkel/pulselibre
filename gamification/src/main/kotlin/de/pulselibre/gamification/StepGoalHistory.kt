package de.pulselibre.gamification

import java.time.LocalDate

/**
 * Historical own profile step goal (the `step_goal` preference) with effective dates. Only entries that were
 * recorded on their effective date apply; a current profile value is never projected back onto earlier days.
 * A null [ProfileStepGoalEntry.steps] means the own goal was explicitly cleared from that date on.
 */
data class ProfileStepGoalEntry(val effectiveFrom: LocalDate, val steps: Int?) {
    init {
        require(steps == null || steps in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS) {
            "profile step goal out of validated range"
        }
    }
}

class ProfileStepGoalHistory(entries: List<ProfileStepGoalEntry>) {
    val entries: List<ProfileStepGoalEntry> = entries.sortedBy { it.effectiveFrom }.also { sorted ->
        require(sorted.zipWithNext().none { (a, b) -> a.effectiveFrom == b.effectiveFrom }) {
            "duplicate effective date in profile step goal history"
        }
    }

    /** Own profile goal active on [day], or null when no own goal was recorded/cleared for that day. */
    fun resolve(day: LocalDate): Int? {
        var low = 0
        var high = entries.size - 1
        var found = -1
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (!entries[mid].effectiveFrom.isAfter(day)) {
                found = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return if (found >= 0) entries[found].steps else null
    }

    fun hasEntryFor(day: LocalDate): Boolean = entries.any { it.effectiveFrom == day }

    fun withChange(effectiveFrom: LocalDate, steps: Int?): ProfileStepGoalHistory {
        require(steps == null || steps in StepGoalRule.MIN_STEPS..StepGoalRule.MAX_STEPS) {
            "profile step goal out of validated range"
        }
        val existing = entries.indexOfFirst { it.effectiveFrom == effectiveFrom }
        return if (existing >= 0) {
            val updated = entries.toMutableList()
            updated[existing] = ProfileStepGoalEntry(effectiveFrom, steps)
            ProfileStepGoalHistory(updated)
        } else ProfileStepGoalHistory(entries + ProfileStepGoalEntry(effectiveFrom, steps))
    }

    /** Deterministic portable line format used by the local preferences store. */
    fun encode(): String = entries.joinToString("\n") { "${it.effectiveFrom}=${it.steps?.toString() ?: ""}" }

    override fun equals(other: Any?): Boolean = other is ProfileStepGoalHistory && entries == other.entries
    override fun hashCode(): Int = entries.hashCode()
    override fun toString(): String = "ProfileStepGoalHistory(entries=$entries)"

    companion object {
        val EMPTY = ProfileStepGoalHistory(emptyList())

        fun decode(text: String): ProfileStepGoalHistory {
            if (text.isBlank()) return EMPTY
            val entries = text.lines().filter { it.isNotBlank() }.map { line ->
                val parts = line.split('=')
                require(parts.size == 2) { "invalid profile step goal entry" }
                val day = try {
                    LocalDate.parse(parts[0].trim())
                } catch (_: Exception) {
                    throw IllegalArgumentException("invalid effective date in profile step goal history")
                }
                val raw = parts[1].trim()
                val steps = if (raw.isEmpty()) null else raw.toIntOrNull()
                    ?: throw IllegalArgumentException("invalid step goal in profile step goal history")
                ProfileStepGoalEntry(day, steps)
            }
            return ProfileStepGoalHistory(entries)
        }
    }
}

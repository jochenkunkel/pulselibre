package de.pulselibre


/**
 * #1016: share of the band's stress values per range, using the vendor's ranges: 0–25 rest, 26–50 low,
 * 51–75 medium, 76–100 high. Counts measured values only; no durations are inferred between samples.
 */
object StressRanges {
    enum class Range { REST, LOW, MEDIUM, HIGH }

    fun of(value: Int): Range? = when (value) {
        in 0..25 -> Range.REST
        in 26..50 -> Range.LOW
        in 51..75 -> Range.MEDIUM
        in 76..100 -> Range.HIGH
        else -> null // status codes and invalid values are never counted
    }

    /** Percent per range (largest-remainder rounding, sums to 100), or null without any valid value. */
    fun shares(values: List<Int>): Map<Range, Int>? {
        val counts = values.mapNotNull(::of).groupingBy { it }.eachCount()
        val total = counts.values.sum()
        if (total == 0) return null
        val exact = Range.values().associateWith { 100.0 * (counts[it] ?: 0) / total }
        val floor = exact.mapValues { it.value.toInt() }.toMutableMap()
        var rest = 100 - floor.values.sum()
        exact.entries.sortedByDescending { it.value - it.value.toInt() }.forEach { if (rest > 0) { floor[it.key] = floor.getValue(it.key) + 1; rest-- } }
        return floor
    }

    fun text(values: List<Int>, label: (Range) -> String, template: (String) -> String): String? =
        shares(values)?.let { s -> template(Range.values().joinToString(" · ") { "${label(it)} ${s.getValue(it)} %" }) }

}

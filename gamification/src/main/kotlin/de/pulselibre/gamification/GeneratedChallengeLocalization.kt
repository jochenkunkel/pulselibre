package de.pulselibre.gamification

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Display-only localization for offline generated challenge suggestions. The stored canonical title/description
 * remain unchanged for snapshots and deterministic fingerprints; user-authored custom titles are never touched.
 */
object GeneratedChallengeLocalization {
    fun isGenerated(rule: ChallengeRule): Boolean =
        rule.templateId == null && rule.catalogNumber == null && rule.ruleId.startsWith("generated-")

    fun title(rule: ChallengeRule, language: CatalogLanguage): String? {
        if (!isGenerated(rule)) return null
        val periodText = when (rule.period.kind) {
            PeriodKind.DAY -> phrase(language, "am Tag", "per day", "al día", "par jour")
            PeriodKind.WEEKEND -> phrase(language, "am Wochenende", "at the weekend", "el fin de semana", "le week-end")
            PeriodKind.WEEK -> phrase(language, "pro Woche", "per week", "por semana", "par semaine")
            PeriodKind.MONTH -> phrase(language, "pro Monat", "per month", "al mes", "par mois")
            PeriodKind.QUARTER -> phrase(language, "pro Quartal", "per quarter", "por trimestre", "par trimestre")
            PeriodKind.YEAR -> phrase(language, "pro Jahr", "per year", "al año", "par an")
            PeriodKind.CUSTOM -> phrase(language, "im Zeitraum", "in the period", "en el periodo", "sur la période")
        }
        val parts = rule.goals.joinToString(" + ") { goal ->
            val name = goal.sports.singleOrNull()?.let { sportName(it, language) }
                ?: goal.sportGroup?.let { groupName(it, language) }
            val body = when (goal.kind) {
                GoalKind.ACTIVITY_COUNT -> "${goal.target.toInt()}× ${name ?: phrase(language, "Einheiten", "sessions", "sesiones", "séances")}"
                GoalKind.TOTAL_DISTANCE_METERS -> "${formatNumber(goal.target / 1000.0)} km ${name.orEmpty()}".trim()
                GoalKind.TOTAL_DURATION_SECONDS -> "${formatNumber(goal.target / 60.0)} ${phrase(language, "Minuten", "minutes", "minutos", "minutes")} ${name.orEmpty()}".trim()
                GoalKind.ACTIVE_CALORIES_KCAL -> "${goal.target.toInt()} ${phrase(language, "aktive kcal", "active kcal", "kcal activas", "kcal actives")}"
                GoalKind.STEPS -> "${goal.target.toLong()} ${phrase(language, "Schritte", "steps", "pasos", "pas")}"
                GoalKind.DISTINCT_SPORTS -> "${goal.target.toInt()} ${phrase(language, "Sportarten", "sports", "deportes", "sports")}"
                GoalKind.DISTINCT_ACTIVE_DAYS -> "${goal.target.toInt()} ${phrase(language, "aktive Tage", "active days", "días activos", "jours actifs")}"
                GoalKind.SPORTS_WITH_MIN_ACTIVITIES -> "${goal.target.toInt()} ${phrase(language, "Sportarten", "sports", "deportes", "sports")} " +
                    phrase(language, "mit je", "with", "con", "avec") + " ${goal.perSportMinActivities} ${phrase(language, "Einheiten", "sessions", "sesiones", "séances")}"
                GoalKind.SINGLE_ACTIVITY_THRESHOLD -> {
                    val metric = goal.singleActivityMetric ?: SingleActivityMetric.DISTANCE_METERS
                    val value = if (metric == SingleActivityMetric.DURATION_SECONDS) {
                        "${formatNumber(goal.target / 60.0)} ${phrase(language, "Minuten", "minutes", "minutos", "minutes")}"
                    } else "${formatNumber(goal.target / 1000.0)} km"
                    "${phrase(language, "Einzelaktivität", "Single activity", "Actividad única", "Activité unique")} $value ${name.orEmpty()}".trim()
                }
            }
            body + minimumText(goal, language)
        }
        return "$parts $periodText"
    }

    fun description(rule: ChallengeRule, language: CatalogLanguage): String? {
        val title = title(rule, language) ?: return null
        return "$title (${phrase(language, "frei generierte, offline berechnete Vorlage", "freely generated, offline-calculated template",
            "plantilla generada libremente y calculada sin conexión", "modèle généré librement et calculé hors ligne")})"
    }

    private fun minimumText(goal: GoalSpec, language: CatalogLanguage): String {
        val parts = ArrayList<String>()
        goal.minActivityDistanceMeters?.let { parts += "≥ ${formatNumber(it / 1000.0)} km" }
        goal.minActivityDurationSeconds?.let {
            parts += "≥ ${formatNumber(it / 60.0)} ${phrase(language, "Minuten", "minutes", "minutos", "minutes")}"
        }
        if (parts.isEmpty()) return ""
        val perActivity = phrase(language, "je Aktivität", "per activity", "por actividad", "par activité")
        return " ($perActivity: ${parts.joinToString(", ")})"
    }

    private fun sportName(id: Int, language: CatalogLanguage): String? = when (id) {
        SportIds.RUNNING -> phrase(language, "Laufen", "Running", "Carrera", "Course")
        SportIds.CYCLING -> phrase(language, "Fahrrad", "Cycling", "Bicicleta", "Vélo")
        SportIds.HIKING -> phrase(language, "Wandern", "Hiking", "Senderismo", "Randonnée")
        SportIds.SWIMMING -> phrase(language, "Schwimmen", "Swimming", "Natación", "Natation")
        SportIds.WALKING -> phrase(language, "Gehen", "Walking", "Caminar", "Marche")
        SportIds.ROWING -> phrase(language, "Rudern", "Rowing", "Remo", "Aviron")
        SportIds.E_BIKING -> phrase(language, "E-Bike", "E-bike", "E-bike", "Vélo électrique")
        else -> null
    }

    private fun groupName(group: SportGroup, language: CatalogLanguage): String = when (group) {
        SportGroup.ENDURANCE -> phrase(language, "Ausdauer", "endurance", "resistencia", "endurance")
        SportGroup.STRENGTH -> phrase(language, "Kraft", "strength", "fuerza", "force")
        SportGroup.MOBILITY -> phrase(language, "Mobilität", "mobility", "movilidad", "mobilité")
        SportGroup.GYMNASTICS -> phrase(language, "Gymnastik", "gymnastics", "gimnasia", "gymnastique")
        SportGroup.YOGA -> phrase(language, "Yoga", "yoga", "yoga", "yoga")
    }

    private fun phrase(language: CatalogLanguage, de: String, en: String, es: String, fr: String): String =
        when (language) {
            CatalogLanguage.DE -> de
            CatalogLanguage.EN -> en
            CatalogLanguage.ES -> es
            CatalogLanguage.FR -> fr
        }

    private fun formatNumber(value: Double): String {
        val rounded = (value * 10).roundToInt() / 10.0
        return if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
    }
}

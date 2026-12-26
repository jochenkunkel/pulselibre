package de.pulselibre.gamification

/** One structured, versioned catalogue template. The rule itself is plain declarative data. */
data class ChallengeTemplate(
    val catalogNumber: Int,
    val templateId: String,
    val category: String,
    val title: String,
    val description: String,
    val rule: ChallengeRule,
) {
    fun capability(validator: ChallengeRuleValidator = ChallengeRuleValidator()): CapabilityStatus =
        validator.capability(rule)
}

/**
 * The 120 binding challenge templates of Issue #1381 as versioned data. Categories with no validated sport/metric
 * mapping stay present as capability-gated templates (disabled and reasoned) and are never evaluated as success.
 */
object ChallengeCatalog {
    const val SCHEMA_VERSION = 2

    private const val CATEGORY_WALK = "Gehen und Schritte"
    private const val CATEGORY_RUN = "Laufen"
    private const val CATEGORY_BIKE = "Fahrrad"
    private const val CATEGORY_HIKE = "Wandern"
    private const val CATEGORY_SWIM = "Schwimmen"
    private const val CATEGORY_STRENGTH = "Kraft und Fitness"
    private const val CATEGORY_ACTIVE_TIME = "Aktive Zeit"
    private const val CATEGORY_CALORIES = "Aktivitätsenergie"
    private const val CATEGORY_DIVERSITY = "Vielfalt"
    private const val CATEGORY_COMBO = "Kombinationen"
    private const val CATEGORY_DAYS = "Aktive Tage"
    private const val CATEGORY_LONG = "Langfristig"

    private const val MINUTE = 60.0
    private const val HOUR = 3600.0
    private const val KM = 1000.0

    private fun rule(
        n: Int,
        category: String,
        title: String,
        period: PeriodSpec,
        difficulty: Difficulty,
        goals: List<GoalSpec>,
    ) = ChallengeRule(
        schemaVersion = ChallengeRule.SCHEMA_VERSION,
        ruleId = "catalog-%03d".format(n),
        templateId = "catalog-%03d".format(n),
        catalogNumber = n,
        category = category,
        title = title,
        description = "$title (${periodLabel(period)})",
        period = period,
        goals = goals,
        medals = ChallengeMedalPolicy.feasibleMedals(
            goals = goals,
            windowDays = ChallengeFeasibility.minimumWindowDays(period.kind) ?: 30,
        ),
        difficulty = difficulty,
    )

    private fun periodLabel(period: PeriodSpec): String = when (period.kind) {
        PeriodKind.DAY -> "ein Tag"
        PeriodKind.WEEKEND -> "ein Wochenende"
        PeriodKind.WEEK -> "eine Woche"
        PeriodKind.MONTH -> "ein Monat"
        PeriodKind.QUARTER -> "ein Quartal"
        PeriodKind.YEAR -> "ein Jahr"
        PeriodKind.CUSTOM -> "eigener Zeitraum"
    }

    private fun count(id: String, target: Int, sport: Int? = null, group: SportGroup? = null) =
        GoalSpec(id, GoalKind.ACTIVITY_COUNT, target.toDouble(), sports = sport?.let { setOf(it) } ?: emptySet(), sportGroup = group)

    private fun distance(id: String, meters: Double, sport: Int? = null) =
        GoalSpec(id, GoalKind.TOTAL_DISTANCE_METERS, meters, sports = sport?.let { setOf(it) } ?: emptySet())

    private fun duration(id: String, seconds: Double, sport: Int? = null, group: SportGroup? = null) =
        GoalSpec(id, GoalKind.TOTAL_DURATION_SECONDS, seconds, sports = sport?.let { setOf(it) } ?: emptySet(), sportGroup = group)

    private fun kcal(id: String, value: Double) = GoalSpec(id, GoalKind.ACTIVE_CALORIES_KCAL, value)
    private fun steps(id: String, value: Long) = GoalSpec(id, GoalKind.STEPS, value.toDouble())
    private fun sports(id: String, count: Int, group: SportGroup? = null) =
        GoalSpec(id, GoalKind.DISTINCT_SPORTS, count.toDouble(), sportGroup = group)
    private fun activeDays(id: String, count: Int) = GoalSpec(id, GoalKind.DISTINCT_ACTIVE_DAYS, count.toDouble())
    private fun eachSport(id: String, sportsCount: Int, minEach: Int) =
        GoalSpec(id, GoalKind.SPORTS_WITH_MIN_ACTIVITIES, sportsCount.toDouble(), perSportMinActivities = minEach)
    private fun singleDistance(id: String, meters: Double, sport: Int) =
        GoalSpec(id, GoalKind.SINGLE_ACTIVITY_THRESHOLD, meters, sports = setOf(sport),
            singleActivityMetric = SingleActivityMetric.DISTANCE_METERS)

    private val templateList: List<ChallengeTemplate> = buildList {
        fun add(n: Int, category: String, title: String, period: PeriodSpec, difficulty: Difficulty, vararg goals: GoalSpec) {
            val r = rule(n, category, title, period, difficulty, goals.toList())
            add(ChallengeTemplate(n, r.templateId!!, category, title, r.description, r))
        }
        val WEEK = PeriodSpec.week()
        val WEEKEND = PeriodSpec.weekend()
        val MONTH = PeriodSpec.month()
        val QUARTER = PeriodSpec.quarter()
        val YEAR = PeriodSpec.year()

        // 1–10 Gehen und Schritte
        add(1, CATEGORY_WALK, "25.000 Schritte am Wochenende", WEEKEND, Difficulty.NORMAL, steps("steps", 25_000))
        add(2, CATEGORY_WALK, "50.000 Schritte/Woche", WEEK, Difficulty.EASY, steps("steps", 50_000))
        add(3, CATEGORY_WALK, "75.000 Schritte/Woche", WEEK, Difficulty.NORMAL, steps("steps", 75_000))
        add(4, CATEGORY_WALK, "100.000 Schritte/Woche", WEEK, Difficulty.CHALLENGING, steps("steps", 100_000))
        add(5, CATEGORY_WALK, "250.000 Schritte/Monat", MONTH, Difficulty.EASY, steps("steps", 250_000))
        add(6, CATEGORY_WALK, "500.000 Schritte/Monat", MONTH, Difficulty.NORMAL, steps("steps", 500_000))
        add(7, CATEGORY_WALK, "1 Mio. Schritte/Quartal", QUARTER, Difficulty.CHALLENGING, steps("steps", 1_000_000))
        add(8, CATEGORY_WALK, "10 km Gehen/Woche", WEEK, Difficulty.EASY, distance("distance", 10 * KM, SportIds.WALKING))
        add(9, CATEGORY_WALK, "25 km Gehen/Woche", WEEK, Difficulty.NORMAL, distance("distance", 25 * KM, SportIds.WALKING))
        add(10, CATEGORY_WALK, "100 km Gehen/Monat", MONTH, Difficulty.CHALLENGING, distance("distance", 100 * KM, SportIds.WALKING))

        // 11–20 Laufen
        add(11, CATEGORY_RUN, "2 Läufe/Woche", WEEK, Difficulty.EASY, count("runs", 2, SportIds.RUNNING))
        add(12, CATEGORY_RUN, "3 Läufe/Woche", WEEK, Difficulty.NORMAL, count("runs", 3, SportIds.RUNNING))
        add(13, CATEGORY_RUN, "5 Läufe/Monat", MONTH, Difficulty.EASY, count("runs", 5, SportIds.RUNNING))
        add(14, CATEGORY_RUN, "10 Läufe/Monat", MONTH, Difficulty.NORMAL, count("runs", 10, SportIds.RUNNING))
        add(15, CATEGORY_RUN, "5 km in einem Lauf", MONTH, Difficulty.NORMAL, singleDistance("single_run", 5 * KM, SportIds.RUNNING))
        add(16, CATEGORY_RUN, "10 km/Woche", WEEK, Difficulty.EASY, distance("distance", 10 * KM, SportIds.RUNNING))
        add(17, CATEGORY_RUN, "20 km/Woche", WEEK, Difficulty.NORMAL, distance("distance", 20 * KM, SportIds.RUNNING))
        add(18, CATEGORY_RUN, "50 km/Monat", MONTH, Difficulty.NORMAL, distance("distance", 50 * KM, SportIds.RUNNING))
        add(19, CATEGORY_RUN, "100 km/Monat", MONTH, Difficulty.CHALLENGING, distance("distance", 100 * KM, SportIds.RUNNING))
        add(20, CATEGORY_RUN, "120 Minuten/Monat", MONTH, Difficulty.EASY, duration("duration", 120 * MINUTE, SportIds.RUNNING))

        // 21–30 Fahrrad
        add(21, CATEGORY_BIKE, "2 Touren/Woche", WEEK, Difficulty.EASY, count("tours", 2, SportIds.CYCLING))
        add(22, CATEGORY_BIKE, "3 Touren/Woche", WEEK, Difficulty.NORMAL, count("tours", 3, SportIds.CYCLING))
        add(23, CATEGORY_BIKE, "5 Touren/Monat", MONTH, Difficulty.EASY, count("tours", 5, SportIds.CYCLING))
        add(24, CATEGORY_BIKE, "10 Touren/Monat", MONTH, Difficulty.NORMAL, count("tours", 10, SportIds.CYCLING))
        add(25, CATEGORY_BIKE, "20 km in einer Tour", MONTH, Difficulty.NORMAL, singleDistance("single_tour", 20 * KM, SportIds.CYCLING))
        add(26, CATEGORY_BIKE, "50 km/Woche", WEEK, Difficulty.EASY, distance("distance", 50 * KM, SportIds.CYCLING))
        add(27, CATEGORY_BIKE, "100 km/Monat", MONTH, Difficulty.NORMAL, distance("distance", 100 * KM, SportIds.CYCLING))
        add(28, CATEGORY_BIKE, "250 km/Monat", MONTH, Difficulty.CHALLENGING, distance("distance", 250 * KM, SportIds.CYCLING))
        add(29, CATEGORY_BIKE, "500 km/Quartal", QUARTER, Difficulty.CHALLENGING, distance("distance", 500 * KM, SportIds.CYCLING))
        add(30, CATEGORY_BIKE, "300 Minuten/Monat", MONTH, Difficulty.NORMAL, duration("duration", 300 * MINUTE, SportIds.CYCLING))

        // 31–40 Wandern
        add(31, CATEGORY_HIKE, "2 Wanderungen/Monat", MONTH, Difficulty.EASY, count("hikes", 2, SportIds.HIKING))
        add(32, CATEGORY_HIKE, "3 Wanderungen/Monat", MONTH, Difficulty.NORMAL, count("hikes", 3, SportIds.HIKING))
        add(33, CATEGORY_HIKE, "4 Wanderungen/Monat", MONTH, Difficulty.CHALLENGING, count("hikes", 4, SportIds.HIKING))
        add(34, CATEGORY_HIKE, "10 Wanderungen/Quartal", QUARTER, Difficulty.NORMAL, count("hikes", 10, SportIds.HIKING))
        add(35, CATEGORY_HIKE, "5 km in einer Wanderung", MONTH, Difficulty.EASY, singleDistance("single_hike", 5 * KM, SportIds.HIKING))
        add(36, CATEGORY_HIKE, "10 km/Woche", WEEK, Difficulty.EASY, distance("distance", 10 * KM, SportIds.HIKING))
        add(37, CATEGORY_HIKE, "20 km/Monat", MONTH, Difficulty.EASY, distance("distance", 20 * KM, SportIds.HIKING))
        add(38, CATEGORY_HIKE, "50 km/Monat", MONTH, Difficulty.NORMAL, distance("distance", 50 * KM, SportIds.HIKING))
        add(39, CATEGORY_HIKE, "100 km/Quartal", QUARTER, Difficulty.NORMAL, distance("distance", 100 * KM, SportIds.HIKING))
        add(40, CATEGORY_HIKE, "300 Minuten/Monat", MONTH, Difficulty.EASY, duration("duration", 300 * MINUTE, SportIds.HIKING))

        // 41–50 Schwimmen
        add(41, CATEGORY_SWIM, "2 Einheiten/Woche", WEEK, Difficulty.EASY, count("sessions", 2, SportIds.SWIMMING))
        add(42, CATEGORY_SWIM, "4 Einheiten/Monat", MONTH, Difficulty.EASY, count("sessions", 4, SportIds.SWIMMING))
        add(43, CATEGORY_SWIM, "8 Einheiten/Monat", MONTH, Difficulty.NORMAL, count("sessions", 8, SportIds.SWIMMING))
        add(44, CATEGORY_SWIM, "12 Einheiten/Quartal", QUARTER, Difficulty.EASY, count("sessions", 12, SportIds.SWIMMING))
        add(45, CATEGORY_SWIM, "500 m in einer Einheit", MONTH, Difficulty.EASY, singleDistance("single_swim", 500.0, SportIds.SWIMMING))
        add(46, CATEGORY_SWIM, "1 km in einer Einheit", MONTH, Difficulty.NORMAL, singleDistance("single_swim", 1 * KM, SportIds.SWIMMING))
        add(47, CATEGORY_SWIM, "2 km/Woche", WEEK, Difficulty.NORMAL, distance("distance", 2 * KM, SportIds.SWIMMING))
        add(48, CATEGORY_SWIM, "5 km/Monat", MONTH, Difficulty.EASY, distance("distance", 5 * KM, SportIds.SWIMMING))
        add(49, CATEGORY_SWIM, "10 km/Quartal", QUARTER, Difficulty.NORMAL, distance("distance", 10 * KM, SportIds.SWIMMING))
        add(50, CATEGORY_SWIM, "120 Minuten/Monat", MONTH, Difficulty.EASY, duration("duration", 120 * MINUTE, SportIds.SWIMMING))

        // 51–60 Kraft und Fitness (Kraft/Gymnastik/Yoga ohne validierte Sportzuordnung -> capability-gesteuert deaktiviert)
        add(51, CATEGORY_STRENGTH, "2 Krafttrainings/Woche", WEEK, Difficulty.NORMAL, count("sessions", 2, group = SportGroup.STRENGTH))
        add(52, CATEGORY_STRENGTH, "3 Krafttrainings/Woche", WEEK, Difficulty.CHALLENGING, count("sessions", 3, group = SportGroup.STRENGTH))
        add(53, CATEGORY_STRENGTH, "8 Krafttrainings/Monat", MONTH, Difficulty.NORMAL, count("sessions", 8, group = SportGroup.STRENGTH))
        add(54, CATEGORY_STRENGTH, "12 Krafttrainings/Monat", MONTH, Difficulty.CHALLENGING, count("sessions", 12, group = SportGroup.STRENGTH))
        add(55, CATEGORY_STRENGTH, "60 Minuten Kraft/Woche", WEEK, Difficulty.NORMAL, duration("duration", 60 * MINUTE, group = SportGroup.STRENGTH))
        add(56, CATEGORY_STRENGTH, "120 Minuten Kraft/Woche", WEEK, Difficulty.CHALLENGING, duration("duration", 120 * MINUTE, group = SportGroup.STRENGTH))
        add(57, CATEGORY_STRENGTH, "300 Minuten Kraft/Monat", MONTH, Difficulty.CHALLENGING, duration("duration", 300 * MINUTE, group = SportGroup.STRENGTH))
        add(58, CATEGORY_STRENGTH, "2 Gymnastikeinheiten/Woche", WEEK, Difficulty.NORMAL, count("sessions", 2, group = SportGroup.GYMNASTICS))
        add(59, CATEGORY_STRENGTH, "4 Yogaeinheiten/Monat", MONTH, Difficulty.EASY, count("sessions", 4, group = SportGroup.YOGA))
        add(60, CATEGORY_STRENGTH, "120 Minuten Mobilität/Monat", MONTH, Difficulty.EASY,
            duration("duration", 120 * MINUTE, SportIds.MOBILITY))

        // 61–70 Aktive Zeit
        add(61, CATEGORY_ACTIVE_TIME, "60 Minuten/Wochenende", WEEKEND, Difficulty.EASY, duration("duration", 60 * MINUTE))
        add(62, CATEGORY_ACTIVE_TIME, "90 Minuten/Woche", WEEK, Difficulty.EASY, duration("duration", 90 * MINUTE))
        add(63, CATEGORY_ACTIVE_TIME, "150 Minuten/Woche", WEEK, Difficulty.NORMAL, duration("duration", 150 * MINUTE))
        add(64, CATEGORY_ACTIVE_TIME, "200 Minuten/Woche", WEEK, Difficulty.NORMAL, duration("duration", 200 * MINUTE))
        add(65, CATEGORY_ACTIVE_TIME, "300 Minuten/Woche", WEEK, Difficulty.CHALLENGING, duration("duration", 300 * MINUTE))
        add(66, CATEGORY_ACTIVE_TIME, "600 Minuten/Monat", MONTH, Difficulty.EASY, duration("duration", 600 * MINUTE))
        add(67, CATEGORY_ACTIVE_TIME, "900 Minuten/Monat", MONTH, Difficulty.NORMAL, duration("duration", 900 * MINUTE))
        add(68, CATEGORY_ACTIVE_TIME, "1200 Minuten/Monat", MONTH, Difficulty.CHALLENGING, duration("duration", 1200 * MINUTE))
        add(69, CATEGORY_ACTIVE_TIME, "30 Stunden/Quartal", QUARTER, Difficulty.NORMAL, duration("duration", 30 * HOUR))
        add(70, CATEGORY_ACTIVE_TIME, "100 Stunden/Jahr", YEAR, Difficulty.NORMAL, duration("duration", 100 * HOUR))

        // 71–80 Aktivitätsenergie (explizit aktive kcal, kein Gesamtverbrauch/Defizit)
        add(71, CATEGORY_CALORIES, "500 aktive kcal/Wochenende", WEEKEND, Difficulty.EASY, kcal("kcal", 500.0))
        add(72, CATEGORY_CALORIES, "1000 aktive kcal/Woche", WEEK, Difficulty.EASY, kcal("kcal", 1_000.0))
        add(73, CATEGORY_CALORIES, "1500 aktive kcal/Woche", WEEK, Difficulty.NORMAL, kcal("kcal", 1_500.0))
        add(74, CATEGORY_CALORIES, "2000 aktive kcal/Woche", WEEK, Difficulty.NORMAL, kcal("kcal", 2_000.0))
        add(75, CATEGORY_CALORIES, "2500 aktive kcal/Woche", WEEK, Difficulty.CHALLENGING, kcal("kcal", 2_500.0))
        add(76, CATEGORY_CALORIES, "4000 aktive kcal/Monat", MONTH, Difficulty.EASY, kcal("kcal", 4_000.0))
        add(77, CATEGORY_CALORIES, "6000 aktive kcal/Monat", MONTH, Difficulty.NORMAL, kcal("kcal", 6_000.0))
        add(78, CATEGORY_CALORIES, "8000 aktive kcal/Monat", MONTH, Difficulty.NORMAL, kcal("kcal", 8_000.0))
        add(79, CATEGORY_CALORIES, "10000 aktive kcal/Monat", MONTH, Difficulty.CHALLENGING, kcal("kcal", 10_000.0))
        add(80, CATEGORY_CALORIES, "20000 aktive kcal/Quartal", QUARTER, Difficulty.CHALLENGING, kcal("kcal", 20_000.0))

        // 81–90 Vielfalt
        add(81, CATEGORY_DIVERSITY, "2 Sportarten/Woche", WEEK, Difficulty.EASY, sports("sports", 2))
        add(82, CATEGORY_DIVERSITY, "3 Sportarten/Woche", WEEK, Difficulty.NORMAL, sports("sports", 3))
        add(83, CATEGORY_DIVERSITY, "4 Sportarten/Woche", WEEK, Difficulty.CHALLENGING, sports("sports", 4))
        add(84, CATEGORY_DIVERSITY, "5 Sportarten/Woche", WEEK, Difficulty.CHALLENGING, sports("sports", 5))
        add(85, CATEGORY_DIVERSITY, "3 Sportarten/Monat", MONTH, Difficulty.EASY, sports("sports", 3))
        add(86, CATEGORY_DIVERSITY, "5 Sportarten/Monat", MONTH, Difficulty.NORMAL, sports("sports", 5))
        add(87, CATEGORY_DIVERSITY, "6 Sportarten/Monat", MONTH, Difficulty.NORMAL, sports("sports", 6))
        add(88, CATEGORY_DIVERSITY, "8 Sportarten/Quartal", QUARTER, Difficulty.CHALLENGING, sports("sports", 8))
        add(89, CATEGORY_DIVERSITY, "2 Ausdauer- und 1 Kraftsportart/Monat", MONTH, Difficulty.CHALLENGING,
            sports("endurance_sports", 2, SportGroup.ENDURANCE), sports("strength_sports", 1, SportGroup.STRENGTH))
        add(90, CATEGORY_DIVERSITY, "3 Sportarten mit je 2 Einheiten/Monat", MONTH, Difficulty.CHALLENGING,
            eachSport("each_sport", 3, 2))

        // 91–100 Kombinationen (AND-Teilziele)
        add(91, CATEGORY_COMBO, "2 Läufe + 3 Wanderungen/Monat", MONTH, Difficulty.NORMAL,
            count("runs", 2, SportIds.RUNNING), count("hikes", 3, SportIds.HIKING))
        add(92, CATEGORY_COMBO, "2 Radtouren + 1 Lauf/Woche", WEEK, Difficulty.NORMAL,
            count("tours", 2, SportIds.CYCLING), count("runs", 1, SportIds.RUNNING))
        add(93, CATEGORY_COMBO, "1 Schwimmen + 2 Krafttrainings/Woche", WEEK, Difficulty.CHALLENGING,
            count("swims", 1, SportIds.SWIMMING), count("strength", 2, group = SportGroup.STRENGTH))
        add(94, CATEGORY_COMBO, "10 km Laufen + 50 km Rad/Monat", MONTH, Difficulty.CHALLENGING,
            distance("run_km", 10 * KM, SportIds.RUNNING), distance("bike_km", 50 * KM, SportIds.CYCLING))
        add(95, CATEGORY_COMBO, "20 km Wandern + 100 km Rad/Monat", MONTH, Difficulty.CHALLENGING,
            distance("hike_km", 20 * KM, SportIds.HIKING), distance("bike_km", 100 * KM, SportIds.CYCLING))
        add(96, CATEGORY_COMBO, "5 km Schwimmen + 20 km Laufen/Monat", MONTH, Difficulty.CHALLENGING,
            distance("swim_km", 5 * KM, SportIds.SWIMMING), distance("run_km", 20 * KM, SportIds.RUNNING))
        add(97, CATEGORY_COMBO, "2 Yoga + 2 Kraft/Woche", WEEK, Difficulty.NORMAL,
            count("yoga", 2, group = SportGroup.YOGA), count("strength", 2, group = SportGroup.STRENGTH))
        add(98, CATEGORY_COMBO, "3 Wanderungen + 5 Radtouren/Monat", MONTH, Difficulty.NORMAL,
            count("hikes", 3, SportIds.HIKING), count("tours", 5, SportIds.CYCLING))
        add(99, CATEGORY_COMBO, "60 Minuten Laufen + 120 Minuten Rad/Woche", WEEK, Difficulty.CHALLENGING,
            duration("run_time", 60 * MINUTE, SportIds.RUNNING), duration("bike_time", 120 * MINUTE, SportIds.CYCLING))
        add(100, CATEGORY_COMBO, "Je 2 Einheiten Laufen, Wandern, Rad/Monat", MONTH, Difficulty.NORMAL,
            count("runs", 2, SportIds.RUNNING), count("hikes", 2, SportIds.HIKING), count("tours", 2, SportIds.CYCLING))

        // 101–110 Aktive Tage
        add(101, CATEGORY_DAYS, "2 Sporttage/Woche", WEEK, Difficulty.EASY, activeDays("days", 2))
        add(102, CATEGORY_DAYS, "3 Sporttage/Woche", WEEK, Difficulty.EASY, activeDays("days", 3))
        add(103, CATEGORY_DAYS, "4 Sporttage/Woche", WEEK, Difficulty.NORMAL, activeDays("days", 4))
        add(104, CATEGORY_DAYS, "Beide Wochenendtage aktiv", WEEKEND, Difficulty.EASY, activeDays("days", 2))
        add(105, CATEGORY_DAYS, "5 Sporttage/Monat", MONTH, Difficulty.EASY, activeDays("days", 5))
        add(106, CATEGORY_DAYS, "10 Sporttage/Monat", MONTH, Difficulty.EASY, activeDays("days", 10))
        add(107, CATEGORY_DAYS, "12 Sporttage/Monat", MONTH, Difficulty.NORMAL, activeDays("days", 12))
        add(108, CATEGORY_DAYS, "15 Sporttage/Monat", MONTH, Difficulty.NORMAL, activeDays("days", 15))
        add(109, CATEGORY_DAYS, "30 Sporttage/Quartal", QUARTER, Difficulty.NORMAL, activeDays("days", 30))
        add(110, CATEGORY_DAYS, "100 Sporttage/Jahr", YEAR, Difficulty.CHALLENGING, activeDays("days", 100))

        // 111–120 Langfristig
        add(111, CATEGORY_LONG, "42,195 km Laufen/Quartal", QUARTER, Difficulty.NORMAL, distance("distance", 42_195.0, SportIds.RUNNING))
        add(112, CATEGORY_LONG, "100 km Laufen/Quartal", QUARTER, Difficulty.CHALLENGING, distance("distance", 100 * KM, SportIds.RUNNING))
        add(113, CATEGORY_LONG, "500 km Laufen/Jahr", YEAR, Difficulty.CHALLENGING, distance("distance", 500 * KM, SportIds.RUNNING))
        add(114, CATEGORY_LONG, "1000 km Rad/Jahr", YEAR, Difficulty.NORMAL, distance("distance", 1000 * KM, SportIds.CYCLING))
        add(115, CATEGORY_LONG, "2000 km Rad/Jahr", YEAR, Difficulty.CHALLENGING, distance("distance", 2000 * KM, SportIds.CYCLING))
        add(116, CATEGORY_LONG, "250 km Wandern/Jahr", YEAR, Difficulty.NORMAL, distance("distance", 250 * KM, SportIds.HIKING))
        add(117, CATEGORY_LONG, "500 km Wandern/Jahr", YEAR, Difficulty.CHALLENGING, distance("distance", 500 * KM, SportIds.HIKING))
        add(118, CATEGORY_LONG, "50 Sporteinheiten/Quartal", QUARTER, Difficulty.NORMAL, count("sessions", 50))
        add(119, CATEGORY_LONG, "100 Sporteinheiten/Jahr", YEAR, Difficulty.NORMAL, count("sessions", 100))
        add(120, CATEGORY_LONG, "200 Sporteinheiten/Jahr", YEAR, Difficulty.CHALLENGING, count("sessions", 200))
    }

    /** All 120 catalogue templates in binding order. */
    val TEMPLATES: List<ChallengeTemplate> = templateList.sortedBy { it.catalogNumber }.also {
        require(it.size == 120) { "catalogue must contain exactly 120 templates" }
    }

    private val byNumber = TEMPLATES.associateBy { it.catalogNumber }
    private val byId = TEMPLATES.associateBy { it.templateId }

    fun byNumber(number: Int): ChallengeTemplate? = byNumber[number]
    fun byId(templateId: String): ChallengeTemplate? = byId[templateId]
    fun supported(validator: ChallengeRuleValidator = ChallengeRuleValidator()): List<ChallengeTemplate> =
        TEMPLATES.filter { it.capability(validator).supported }
    fun unsupported(validator: ChallengeRuleValidator = ChallengeRuleValidator()): List<ChallengeTemplate> =
        TEMPLATES.filterNot { it.capability(validator).supported }
}

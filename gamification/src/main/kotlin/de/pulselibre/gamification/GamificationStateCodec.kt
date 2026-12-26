package de.pulselibre.gamification

import java.time.LocalDate
import java.time.ZoneId

/** Versioned, strict JSON codec for durable gamification state (backups/settings store). */
object GamificationStateCodec {
    fun encode(state: GamificationState): String = MiniJson.write(encodeState(state))

    fun decode(text: String): GamificationState {
        val parsed = try {
            MiniJson.parse(text)
        } catch (e: RuntimeException) {
            throw IllegalArgumentException("invalid gamification state JSON: ${e.message}", e)
        }
        val root = objAt(parsed, "state")
        val stateVersion = root.int("schemaVersion")
        require(stateVersion in GamificationState.LEGACY_SCHEMA_VERSION..GamificationState.SCHEMA_VERSION) {
            "unsupported gamification state schemaVersion"
        }
        val preferences = decodePreferences(root.obj("preferences"))
        val customRules = root.arr("customRules").mapIndexed { index, item -> decodeRule(objAt(item, "customRules[$index]")) }
        val instances = root.arr("instances").mapIndexed { index, item -> decodeInstance(objAt(item, "instances[$index]")) }
        val nonce = root.long("suggestionNonce")
        return GamificationState(
            schemaVersion = GamificationState.SCHEMA_VERSION,
            preferences = preferences,
            customRules = customRules,
            instances = instances,
            suggestionNonce = nonce,
        )
    }

    private fun encodeState(state: GamificationState): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to state.schemaVersion,
        "preferences" to encodePreferences(state.preferences),
        "customRules" to state.customRules.map(::encodeRule),
        "instances" to state.instances.map(::encodeInstance),
        "suggestionNonce" to state.suggestionNonce,
    )

    private fun encodePeriod(period: PeriodSpec): Map<String, Any?> = linkedMapOf(
        "kind" to period.kind.name,
        "customStartEpochDay" to period.customStartEpochDay,
        "customEndEpochDayExclusive" to period.customEndEpochDayExclusive,
    )

    private fun encodeGoal(goal: GoalSpec): Map<String, Any?> = linkedMapOf(
        "id" to goal.id,
        "kind" to goal.kind.name,
        "target" to goal.target,
        "sports" to goal.sports.sorted(),
        "sportGroup" to goal.sportGroup?.name,
        "singleActivityMetric" to goal.singleActivityMetric?.name,
        "perSportMinActivities" to goal.perSportMinActivities,
        "minActivityDurationSeconds" to goal.minActivityDurationSeconds,
        "minActivityDistanceMeters" to goal.minActivityDistanceMeters,
    ) + (if (goal.legacyMinActivityCaloriesKcal != null) {
        mapOf("minActivityCaloriesKcal" to goal.legacyMinActivityCaloriesKcal)
    } else emptyMap())

    private fun encodeRule(rule: ChallengeRule): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to rule.schemaVersion,
        "ruleId" to rule.ruleId,
        "templateId" to rule.templateId,
        "catalogNumber" to rule.catalogNumber,
        "category" to rule.category,
        "title" to rule.title,
        "description" to rule.description,
        "period" to encodePeriod(rule.period),
        "goals" to rule.goals.map(::encodeGoal),
        "medals" to buildMap {
            put("bronzeRatio", rule.medals.bronzeRatio)
            put("silverRatio", rule.medals.silverRatio)
            put("goldRatio", rule.medals.goldRatio)
            if (rule.medals.legacyNonStrict) put("legacyNonStrict", true)
        },
        "difficulty" to rule.difficulty.name,
        "repetition" to linkedMapOf(
            "enabled" to rule.repetition.enabled,
            "interval" to rule.repetition.interval?.name,
            "maxInstances" to rule.repetition.maxInstances,
        ),
    ) + (if (rule.unavailableReasons.isNotEmpty()) {
        mapOf("unavailableReasons" to rule.unavailableReasons)
    } else emptyMap())

    private fun encodeSnapshot(snapshot: ChallengeSnapshot): Map<String, Any?> = linkedMapOf(
        "instanceId" to snapshot.instanceId,
        "schemaVersion" to snapshot.schemaVersion,
        "rule" to encodeRule(snapshot.rule),
        "windowStart" to snapshot.window.start.toString(),
        "windowEndExclusive" to snapshot.window.endExclusive.toString(),
        "zoneId" to snapshot.zoneId,
        "acceptedAtEpochMs" to snapshot.acceptedAtEpochMs,
    )

    private fun encodeInstance(instance: ChallengeInstance): Map<String, Any?> = linkedMapOf(
        "snapshot" to encodeSnapshot(instance.snapshot),
        "state" to instance.state.name,
        "createdAtEpochMs" to instance.createdAtEpochMs,
        "cancelledAtEpochMs" to instance.cancelledAtEpochMs,
    )

    private fun encodePreferences(preferences: StreakPreferences): Map<String, Any?> = linkedMapOf(
        "gamificationEnabled" to preferences.gamificationEnabled,
        "challengesEnabled" to preferences.challengesEnabled,
        "streaksEnabled" to preferences.streaksEnabled,
        "showOnHome" to preferences.showOnHome,
        "enabledMetrics" to preferences.enabledMetrics.map { it.name }.sorted(),
        "stepDynamicCap" to preferences.stepDynamicCap,
        "histories" to preferences.histories.entries.sortedBy { it.key.name }.associate { (metric, history) ->
            metric.name to history.entries.map { entry ->
                linkedMapOf(
                    "effectiveFrom" to entry.effectiveFrom.toString(),
                    "metric" to entry.settings.metric.name,
                    "stepRule" to when (val rule = entry.settings.stepRule) {
                        is StepGoalRule.Fixed -> linkedMapOf("type" to "fixed", "steps" to rule.steps)
                        is StepGoalRule.DynamicEffective -> linkedMapOf("type" to "dynamic", "capSteps" to rule.capSteps)
                        null -> null
                    },
                    "fixedTarget" to entry.settings.fixedTarget,
                ).let { map ->
                    if (entry.origin == GoalHistoryOrigin.RECORDED) map
                    else map + ("origin" to entry.origin.name)
                }
            }
        },
        "pauseDates" to preferences.pauseDates.map { it.toString() }.sorted(),
        "retroactiveFixedGoals" to preferences.retroactiveFixedGoals.entries.sortedBy { it.key.name }
            .associate { it.key.name to it.value },
    )

    private fun decodePeriod(obj: Obj): PeriodSpec = PeriodSpec(
        kind = enumValue<PeriodKind>(obj.str("kind"), "period.kind"),
        customStartEpochDay = obj.optLong("customStartEpochDay"),
        customEndEpochDayExclusive = obj.optLong("customEndEpochDayExclusive"),
    )

    private fun decodeGoal(obj: Obj): GoalSpec {
        val sports = obj.optArr("sports")?.map { item ->
            (item as? Number)?.toInt() ?: throw IllegalArgumentException("goal.sports must contain integers")
        }?.toSet() ?: emptySet()
        return GoalSpec(
            id = obj.str("id"),
            kind = enumValue(obj.str("kind"), "goal.kind"),
            target = obj.double("target"),
            sports = sports,
            sportGroup = obj.optStr("sportGroup")?.let { enumValue<SportGroup>(it, "goal.sportGroup") },
            singleActivityMetric = obj.optStr("singleActivityMetric")?.let { enumValue<SingleActivityMetric>(it, "goal.singleActivityMetric") },
            perSportMinActivities = obj.optInt("perSportMinActivities"),
            minActivityDurationSeconds = obj.optDouble("minActivityDurationSeconds"),
            minActivityDistanceMeters = obj.optDouble("minActivityDistanceMeters"),
            legacyMinActivityCaloriesKcal = obj.optDouble("minActivityCaloriesKcal"),
        )
    }

    private fun decodeRule(obj: Obj): ChallengeRule {
        val version = obj.int("schemaVersion")
        require(version in ChallengeMigrations.LEGACY_RULE_VERSION..ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge rule schemaVersion $version"
        }
        val legacy = version < ChallengeRule.SCHEMA_VERSION
        val medals = obj.obj("medals")
        val repetition = obj.obj("repetition")
        val bronze = medals.double("bronzeRatio")
        // Legacy v1 always stored numeric silver/gold ratios; v2 allows omitting tiers that are impossible.
        val silver = if (legacy) medals.double("silverRatio") else medals.optDouble("silverRatio")
        val gold = if (legacy) medals.double("goldRatio") else medals.optDouble("goldRatio")
        val strictMedals = bronze == 1.0 &&
            (silver == null || (silver.isFinite() && silver > bronze)) &&
            (gold == null || (gold.isFinite() && silver != null && gold > silver))
        val legacyNonStrict = (medals.optBool("legacyNonStrict") ?: false) || !strictMedals
        val unavailable = obj.optStrings("unavailableReasons")
        val decoded = ChallengeRule(
            schemaVersion = ChallengeRule.SCHEMA_VERSION,
            ruleId = obj.str("ruleId"),
            templateId = obj.optStr("templateId"),
            catalogNumber = obj.optInt("catalogNumber"),
            category = obj.str("category"),
            title = obj.str("title"),
            description = obj.str("description"),
            period = decodePeriod(obj.obj("period")),
            goals = obj.arr("goals").mapIndexed { index, item -> decodeGoal(objAt(item, "goals[$index]")) },
            medals = MedalSpec(
                bronzeRatio = bronze,
                silverRatio = silver,
                goldRatio = gold,
                legacyNonStrict = legacyNonStrict,
            ),
            difficulty = enumValue(obj.str("difficulty"), "difficulty"),
            repetition = RepetitionSpec(
                enabled = repetition.bool("enabled"),
                interval = repetition.optStr("interval")?.let { enumValue<PeriodKind>(it, "repetition.interval") },
                maxInstances = repetition.int("maxInstances"),
            ),
            unavailableReasons = unavailable,
        )
        return ChallengeMigrations.migrateRule(decoded)
    }

    private fun decodeSnapshot(obj: Obj): ChallengeSnapshot {
        val start = parseDate(obj.str("windowStart"), "windowStart")
        val end = parseDate(obj.str("windowEndExclusive"), "windowEndExclusive")
        val zoneId = obj.str("zoneId")
        try { ZoneId.of(zoneId) } catch (_: Exception) { throw IllegalArgumentException("invalid zoneId '$zoneId'") }
        val rawRule = obj.obj("rule")
        val snapshotVersion = obj.int("schemaVersion")
        val ruleVersion = rawRule.int("schemaVersion")
        require(snapshotVersion in ChallengeMigrations.LEGACY_RULE_VERSION..ChallengeRule.SCHEMA_VERSION) {
            "unsupported challenge snapshot schemaVersion $snapshotVersion"
        }
        require(snapshotVersion == ruleVersion) { "snapshot and rule schema versions must match" }
        val rule = decodeRule(rawRule)
        return ChallengeSnapshot(
            instanceId = obj.str("instanceId"),
            schemaVersion = ChallengeRule.SCHEMA_VERSION,
            rule = rule,
            window = CalendarWindow(start, end),
            zoneId = zoneId,
            acceptedAtEpochMs = obj.long("acceptedAtEpochMs"),
        )
    }

    private fun decodeInstance(obj: Obj): ChallengeInstance = ChallengeInstance(
        snapshot = decodeSnapshot(obj.obj("snapshot")),
        state = enumValue(obj.str("state"), "instance.state"),
        createdAtEpochMs = obj.long("createdAtEpochMs"),
        cancelledAtEpochMs = obj.optLong("cancelledAtEpochMs"),
    )

    private fun decodePreferences(obj: Obj): StreakPreferences {
        val metrics = obj.arr("enabledMetrics").map { enumValue<StreakMetric>(it as? String ?: "", "enabledMetrics") }.toSet()
        val historiesObj = obj.obj("histories")
        val histories = LinkedHashMap<StreakMetric, StreakGoalHistory>()
        historiesObj.map.forEach { (key, value) ->
            val metric = enumValue<StreakMetric>(key, "histories key")
            val entries = (value as? List<*>)?.mapIndexed { index, item ->
                val entry = objAt(item, "histories.$key[$index]")
                val entryMetric = enumValue<StreakMetric>(entry.str("metric"), "history.metric")
                val stepRule: StepGoalRule? = entry.map["stepRule"]?.let { raw ->
                    val ruleObj = objAt(raw, "stepRule")
                    when (val type = ruleObj.str("type")) {
                        "fixed" -> StepGoalRule.Fixed(ruleObj.int("steps"))
                        "dynamic" -> StepGoalRule.DynamicEffective(ruleObj.optInt("capSteps"))
                        else -> throw IllegalArgumentException("unknown stepRule type '$type'")
                    }
                }
                val effectiveFrom = parseDate(entry.str("effectiveFrom"), "effectiveFrom")
                val settings = StreakGoalSettings(entryMetric, stepRule, entry.optDouble("fixedTarget"))
                val origin = entry.optStr("origin")?.let { name ->
                    GoalHistoryOrigin.entries.firstOrNull { it.name == name }
                        ?: throw IllegalArgumentException("histories.$key.origin has unknown value '$name'")
                } ?: if (metric == StreakMetric.STEPS &&
                    effectiveFrom == StreakPreferences.LEGACY_DEFAULT_EFFECTIVE &&
                    settings == StreakPreferences.defaultSettings(metric)
                ) GoalHistoryOrigin.LEGACY_DEFAULT_1970 else GoalHistoryOrigin.RECORDED
                GoalHistoryEntry(
                    effectiveFrom = effectiveFrom,
                    settings = settings,
                    origin = origin,
                )
            } ?: throw IllegalArgumentException("histories.$key must be an array")
            histories[metric] = StreakGoalHistory(entries)
        }
        val pauses = obj.arr("pauseDates").map { parseDate(it as? String ?: "", "pauseDates") }.toSet()
        val retroactive: Map<StreakMetric, Double> = when (val raw = obj.map["retroactiveFixedGoals"]) {
            null -> emptyMap() // schema v1/v2 had no retroactive selection; technical migration keeps it absent
            else -> objAt(raw, "preferences.retroactiveFixedGoals").map.map { (key, value) ->
                val metric = enumValue<StreakMetric>(key, "retroactiveFixedGoals key")
                val number = (value as? Number)?.toDouble()?.takeIf { it.isFinite() }
                    ?: throw IllegalArgumentException("preferences.retroactiveFixedGoals.$key must be a finite number")
                metric to number
            }.toMap()
        }
        return StreakPreferences(
            gamificationEnabled = obj.bool("gamificationEnabled"),
            challengesEnabled = obj.bool("challengesEnabled"),
            streaksEnabled = obj.bool("streaksEnabled"),
            showOnHome = obj.bool("showOnHome"),
            enabledMetrics = metrics,
            stepDynamicCap = obj.int("stepDynamicCap"),
            histories = histories,
            pauseDates = pauses,
            retroactiveFixedGoals = retroactive,
        )
    }

    private fun objAt(value: Any?, path: String): Obj {
        val map = value as? Map<*, *> ?: throw IllegalArgumentException("$path must be an object")
        @Suppress("UNCHECKED_CAST")
        return Obj(map as Map<String, Any?>, path)
    }

    private fun parseDate(text: String, field: String): LocalDate = try {
        LocalDate.parse(text)
    } catch (_: Exception) {
        throw IllegalArgumentException("$field is not an ISO date: '$text'")
    }

    private inline fun <reified T : Enum<T>> enumValue(name: String, field: String): T =
        enumValues<T>().firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("$field has unknown value '$name'")

    private class Obj(val map: Map<String, Any?>, val path: String = "object") {
        private fun missing(key: String): Nothing = throw IllegalArgumentException("$path.$key missing")
        fun str(key: String): String = map[key] as? String ?: missing(key)
        fun optStr(key: String): String? = when (val value = map[key]) {
            null -> null
            is String -> value
            else -> throw IllegalArgumentException("$path.$key must be a string")
        }
        fun int(key: String): Int = (map[key] as? Number)?.toInt() ?: missing(key)
        fun optInt(key: String): Int? = when (val value = map[key]) {
            null -> null
            is Number -> value.toInt()
            else -> throw IllegalArgumentException("$path.$key must be a number")
        }
        fun long(key: String): Long = (map[key] as? Number)?.toLong()
            ?: missing(key)
        fun optLong(key: String): Long? = when (val value = map[key]) {
            null -> null
            is Number -> value.toLong()
            else -> throw IllegalArgumentException("$path.$key must be a number")
        }
        fun double(key: String): Double = (map[key] as? Number)?.toDouble()?.takeIf { it.isFinite() }
            ?: missing(key)
        fun optDouble(key: String): Double? = when (val value = map[key]) {
            null -> null
            is Number -> value.toDouble().also { if (!it.isFinite()) throw IllegalArgumentException("$path.$key must be finite") }
            else -> throw IllegalArgumentException("$path.$key must be a number")
        }
        fun bool(key: String): Boolean = map[key] as? Boolean ?: missing(key)
        fun optBool(key: String): Boolean? = when (val value = map[key]) {
            null -> null
            is Boolean -> value
            else -> throw IllegalArgumentException("$path.$key must be a boolean")
        }
        fun optStrings(key: String): List<String> = when (val value = map[key]) {
            null -> emptyList()
            is List<*> -> value.map {
                it as? String ?: throw IllegalArgumentException("$path.$key must contain strings")
            }
            else -> throw IllegalArgumentException("$path.$key must be an array")
        }
        fun obj(key: String): Obj = objAt(map[key] ?: missing(key), "$path.$key")
        fun arr(key: String): List<Any?> = (map[key] as? List<Any?>) ?: missing(key)
        fun optArr(key: String): List<Any?>? = when (val value = map[key]) {
            null -> null
            is List<*> -> value
            else -> throw IllegalArgumentException("$path.$key must be an array")
        }
    }
}

/** Minimal strict JSON writer/parser (no Android or external dependency). Numbers are finite; NaN is rejected. */
internal object MiniJson {
    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWhitespace()
        require(parser.atEnd()) { "trailing content at ${parser.position}" }
        return value
    }

    fun write(value: Any?): String = buildString { writeValue(this, value) }

    private fun writeValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long -> out.append(value.toString())
            is Float -> writeDouble(out, value.toDouble())
            is Double -> writeDouble(out, value)
            is String -> writeString(out, value)
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    require(key is String) { "JSON object keys must be strings" }
                    if (!first) out.append(',')
                    first = false
                    writeString(out, key)
                    out.append(':')
                    writeValue(out, item)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    writeValue(out, item)
                }
                out.append(']')
            }
            else -> throw IllegalArgumentException("unsupported JSON value type ${value.javaClass.name}")
        }
    }

    private fun writeDouble(out: StringBuilder, value: Double) {
        require(value.isFinite()) { "JSON numbers must be finite" }
        if (value == Math.floor(value) && kotlin.math.abs(value) < 9.0e15) {
            out.append(value.toLong().toString())
        } else {
            out.append(value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (ch < ' ') out.append("\\u").append("%04x".format(ch.code)) else out.append(ch)
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        var position: Int = 0
            private set
        fun atEnd(): Boolean = position >= text.length
        fun skipWhitespace() {
            while (position < text.length && text[position] in " \t\r\n") position++
        }
        fun value(): Any? {
            skipWhitespace()
            if (position >= text.length) fail("unexpected end of input")
            return when (val ch = text[position]) {
                '{' -> objectValue()
                '[' -> arrayValue()
                '"' -> stringValue()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (ch == '-' || ch in '0'..'9') numberValue() else fail("unexpected character '$ch'")
            }
        }
        private fun objectValue(): Map<String, Any?> {
            position++
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') { position++; return map }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("object key must be a string")
                val key = stringValue()
                skipWhitespace()
                if (peek() != ':') fail("expected ':'")
                position++
                if (map.containsKey(key)) fail("duplicate key '$key'")
                map[key] = value()
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    '}' -> { position++; return map }
                    else -> fail("expected ',' or '}'")
                }
            }
        }
        private fun arrayValue(): List<Any?> {
            position++
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') { position++; return list }
            while (true) {
                list += value()
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    ']' -> { position++; return list }
                    else -> fail("expected ',' or ']'")
                }
            }
        }
        private fun stringValue(): String {
            if (peek() != '"') fail("expected string")
            position++
            val out = StringBuilder()
            while (position < text.length) {
                val ch = text[position++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> {
                        if (position >= text.length) fail("unterminated escape")
                        when (val esc = text[position++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (position + 4 > text.length) fail("short unicode escape")
                                val hex = text.substring(position, position + 4)
                                val code = hex.toIntOrNull(16) ?: fail("invalid unicode escape")
                                out.append(code.toChar())
                                position += 4
                            }
                            else -> fail("invalid escape '\\$esc'")
                        }
                    }
                    ch < ' ' -> fail("control character in string")
                    else -> out.append(ch)
                }
            }
            fail("unterminated string")
        }
        private fun numberValue(): Any {
            val start = position
            if (peek() == '-') position++
            while (position < text.length && text[position] in '0'..'9') position++
            var isDouble = false
            if (position < text.length && text[position] == '.') {
                isDouble = true; position++
                while (position < text.length && text[position] in '0'..'9') position++
            }
            if (position < text.length && (text[position] == 'e' || text[position] == 'E')) {
                isDouble = true; position++
                if (position < text.length && (text[position] == '+' || text[position] == '-')) position++
                while (position < text.length && text[position] in '0'..'9') position++
            }
            val raw = text.substring(start, position)
            return if (isDouble) {
                raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: fail("invalid number '$raw'")
            } else {
                raw.toLongOrNull()?.let { if (it in Int.MIN_VALUE..Int.MAX_VALUE) it.toInt() else it } ?: fail("invalid number '$raw'")
            }
        }
        private fun literal(expected: String, result: Any?): Any? {
            if (!text.startsWith(expected, position)) fail("expected '$expected'")
            position += expected.length
            return result
        }
        private fun peek(): Char? = if (position < text.length) text[position] else null
        private fun fail(message: String): Nothing = throw IllegalArgumentException("$message at $position")
    }
}

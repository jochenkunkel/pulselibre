package de.pulselibre.gamification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * G8.8-F: machine-readable overview of all 120 challenge templates. The committed JSON is rebuilt from the same
 * production catalog/validator/feasibility objects and compared byte-for-byte, so the overview cannot drift.
 */
class ChallengeTemplateMatrixTest {
    @Test fun templateMatrixFileMatchesCatalogAndTests() {
        val expected = templateMatrixJson()
        val file = File("../docs/architecture/GAMIFICATION_G8_8_TEMPLATE_MATRIX.json")
        assertTrue("matrix file missing: ${file.absolutePath}", file.isFile)
        assertEquals(expected.trim(), file.readText().trim())
    }
}

/** Deterministic JSON; no Android/org.json dependency so the domain module stays Android-free. */
internal fun templateMatrixJson(): String {
    val validator = ChallengeRuleValidator()
    fun esc(s: String): String = buildString {
        append('"')
        for (c in s) when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
        }
        append('"')
    }
    fun num(v: Double): String =
        if (!v.isFinite()) "null" else java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString()
    fun optNum(v: Double?): String = if (v == null) "null" else num(v)
    fun optInt(v: Int?): String = if (v == null) "null" else v.toString()
    fun arr(values: List<String>): String = values.joinToString(", ", "[", "]")
    fun block(lines: List<String>, depth: Int): String {
        val pad = "  ".repeat(depth)
        val inner = "  ".repeat(depth + 1)
        return "{\n" + lines.joinToString(",\n") { inner + it } + "\n" + pad + "}"
    }
    val templates = ChallengeCatalog.TEMPLATES
    val supported = templates.count { it.capability(validator).supported }
    val entries = templates.map { template ->
        val rule = template.rule
        val validation = validator.validate(rule)
        val capability = validator.capability(rule)
        val report = ChallengeFeasibility.check(rule, ChallengeFeasibility.windowDays(rule.period), CapabilityCatalog.PRODUCTION, validator)
        val accepted = ChallengeSnapshots.accept(rule, java.time.LocalDate.of(2026, 3, 2), java.time.ZoneId.of("Europe/Berlin"), 1_000L, "matrix-${template.catalogNumber}", validator)
        val acceptance = when {
            accepted is AcceptanceResult.Accepted -> "ACCEPTED"
            capability.supported -> "REJECTED_UNEXPECTED"
            else -> "REJECTED_CAPABILITY"
        }
        val emptyNoFalseSuccess = if (accepted is AcceptanceResult.Accepted) {
            val snap = accepted.snapshot
            val eval = ChallengeEngine.evaluate(snap, ChallengeData.EMPTY, snap.startEpochMs + 1_000L, validator)
            eval.status != ChallengeStatus.REACHED && eval.medal == MedalTier.NONE && eval.goals.none { it.satisfied }
        } else true
        val pass = validation.isEmpty() && report.thresholdsFeasible && emptyNoFalseSuccess &&
            (if (capability.supported) acceptance == "ACCEPTED" else acceptance == "REJECTED_CAPABILITY")
        val goals = rule.goals.map { g ->
            block(listOf(
                "\"id\": ${esc(g.id)}",
                "\"kind\": ${esc(g.kind.name)}",
                "\"target\": ${num(g.target)}",
                "\"sports\": ${arr(g.sports.sorted().map { it.toString() })}",
                "\"sportGroup\": ${g.sportGroup?.let { esc(it.name) } ?: "null"}",
                "\"singleActivityMetric\": ${g.singleActivityMetric?.let { esc(it.name) } ?: "null"}",
                "\"perSportMinActivities\": ${optInt(g.perSportMinActivities)}",
                "\"minActivityDurationSeconds\": ${optNum(g.minActivityDurationSeconds)}",
                "\"minActivityDistanceMeters\": ${optNum(g.minActivityDistanceMeters)}",
                "\"hasMinimumRequirements\": ${g.hasMinimumRequirements}",
            ), 4)
        }
        block(listOf(
            "\"catalogNumber\": ${template.catalogNumber}",
            "\"templateId\": ${esc(template.templateId)}",
            "\"ruleId\": ${esc(rule.ruleId)}",
            "\"category\": ${esc(template.category)}",
            "\"title\": ${esc(template.title)}",
            "\"period\": ${block(listOf(
                "\"kind\": ${esc(rule.period.kind.name)}",
                "\"minimumWindowDays\": ${ChallengeFeasibility.minimumWindowDays(rule.period.kind) ?: "null"}",
            ), 4)}",
            "\"goals\": [\n" + goals.joinToString(",\n") { "      $it" } + "\n    ]",
            "\"medals\": ${block(listOf(
                "\"bronzeRatio\": ${num(rule.medals.bronzeRatio)}",
                "\"silverRatio\": ${optNum(rule.medals.silverRatio)}",
                "\"goldRatio\": ${optNum(rule.medals.goldRatio)}",
                "\"legacyNonStrict\": ${rule.medals.legacyNonStrict}",
            ), 3)}",
            "\"minimumRequirements\": ${block(listOf(
                "\"hasAny\": ${rule.goals.any { it.hasMinimumRequirements }}",
                "\"durationSeconds\": ${arr(rule.goals.mapNotNull { it.minActivityDurationSeconds }.map(::num))}",
                "\"distanceMeters\": ${arr(rule.goals.mapNotNull { it.minActivityDistanceMeters }.map(::num))}",
            ), 3)}",
            "\"capability\": ${block(listOf(
                "\"supported\": ${capability.supported}",
                "\"reasons\": ${arr(capability.reasons.map(::esc))}",
            ), 3)}",
            "\"feasibility\": ${block(listOf(
                "\"windowDays\": ${ChallengeFeasibility.windowDays(rule.period)}",
                "\"thresholdsFeasible\": ${report.thresholdsFeasible}",
                "\"issues\": ${arr(report.thresholdIssues.map(::esc))}",
            ), 3)}",
            "\"testResult\": ${block(listOf(
                "\"mode\": ${esc(if (capability.supported) "SUPPORTED_ACCEPTED" else "CAPABILITY_DISABLED_EXPECTED")}",
                "\"structuralValidation\": ${esc(if (validation.isEmpty()) "PASS" else "FAIL")}",
                "\"acceptance\": ${esc(acceptance)}",
                "\"emptyDataNoFalseSuccess\": ${if (emptyNoFalseSuccess) "\"PASS\"" else "\"FAIL\""}",
                "\"overall\": ${esc(if (pass) "PASS" else "FAIL")}",
            ), 3)}",
        ), 2)
    }
    return block(listOf(
        "\"schema\": \"pulselibre.gamification.template-matrix.v1\"",
        "\"catalogSchemaVersion\": ${ChallengeCatalog.SCHEMA_VERSION}",
        "\"templateCount\": ${templates.size}",
        "\"supportedCount\": $supported",
        "\"capabilityDisabledCount\": ${templates.size - supported}",
        "\"note\": ${esc("Technische Machbarkeits-/Capability-Prüfung; reine technische Grenzen, keine Trainingsempfehlung.")}",
        "\"verificationSuite\": ${esc("ChallengeCatalogTest.all120TemplatesHaveFeasibleThresholdsAndEveryOfferedTierIsReachable; ChallengeF88RegressionTest; ChallengeTemplateMatrixTest")}",
        "\"templates\": [\n" + entries.joinToString(",\n") { "    $it" } + "\n  ]",
    ), 0) + "\n"
}

package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Welle 16D Q3: canonical dashboard local-day boundary regressions (DST, boundaries, delayed, multi-device). */
@RunWith(AndroidJUnit4::class)
class Wave16dDashboardDayBoundaryInstrumentedTest {
    private class IsolatedContext(private val base: Context, private val root: File) : ContextWrapper(base) {
        private val prefNames = LinkedHashSet<String>()
        private val files = File(root, "files").apply { mkdirs() }
        private val noBackup = File(root, "no_backup").apply { mkdirs() }
        private val cache = File(root, "cache").apply { mkdirs() }
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = files
        override fun getNoBackupFilesDir(): File = noBackup
        override fun getCacheDir(): File = cache
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val disk = "w16d-day-${root.name}-$name"
            prefNames += disk
            return base.getSharedPreferences(disk, mode)
        }
        override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
            openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?,
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        fun cleanup() {
            prefNames.forEach { base.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit() }
            root.deleteRecursively()
        }
    }

    private fun isolated(label: String): IsolatedContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16d-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private fun record(
        device: String,
        metric: String,
        measuredAt: Long,
        value: Double,
        unit: String,
        sample: String,
        receivedAt: Long = measuredAt + 10L,
    ) = CanonicalObservationRecord(
        deviceId = device,
        metric = metric,
        measuredAtEpochMillis = measuredAt,
        value = value,
        unit = unit,
        sampleId = sample,
        receivedAtEpochMillis = receivedAt,
        provenance = GenericObservationProvenance(
            protocol = "garmin-realtime",
            sourceKind = GenericObservationSourceKind.LIVE,
            qualityCode = null,
            timeBasis = "TEST_DAY_BOUNDARY",
            schemaVersion = 1,
        ),
    )

    private fun metrics(context: Context, now: java.time.Instant): Map<String, String> =
        CirqaDashboardReader(context).read(now).metrics.associate { it.title to it.value }

    @Test fun todayGoalWithoutStepsIsShownAndMissingGoalIsAbsent() {
        val previous = TimeZone.getDefault()
        val context = isolated("goal-no-steps")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val dayStart = LocalDate.of(2026, 12, 25).atStartOfDay(zone).toInstant().toEpochMilli()
            val store = DatabaseCanonicalObservationStore(context)
            assertTrue(store.appendAtomic(listOf(
                record("w16d-goal-device", "step_goal", dayStart + 3_600_000L, 9_000.0, "steps", "goal-today"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-goal-device"))
            val values = metrics(context, now)
            assertEquals("Keine Messdaten", values["Schritte (Tageszähler)"])
            assertTrue("today's goal must be visible without today's steps: ${values["Schrittziel"]}",
                values["Schrittziel"]!!.startsWith("9000"))

            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-no-goal-device"))
            assertTrue(store.appendAtomic(listOf(
                record("w16d-no-goal-device", "steps", dayStart + 3_600_000L, 500.0, "steps", "steps-today"),
            )).committed)
            val noGoal = metrics(context, now)
            assertTrue("today's steps must be visible", noGoal["Schritte (Tageszähler)"]!!.startsWith("500"))
            assertEquals("missing goal must stay missing, never invent 0", "Keine Messdaten", noGoal["Schrittziel"])
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun exactLocalDayBoundariesAndDelayedArrivalDoNotLeakAcrossDays() {
        val previous = TimeZone.getDefault()
        val context = isolated("boundaries")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val date = LocalDate.of(2026, 12, 25)
            val dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val now = date.atTime(12, 0).atZone(zone).toInstant()
            val store = DatabaseCanonicalObservationStore(context)
            assertTrue(store.appendAtomic(listOf(
                // Yesterday 23:59:59.999 must be excluded.
                record("w16d-boundary", "step_goal", dayStart - 1L, 1_111.0, "steps", "goal-yesterday"),
                record("w16d-boundary", "steps", dayStart - 1L, 10.0, "steps", "steps-yesterday"),
                // Exact local midnight is included.
                record("w16d-boundary", "step_goal", dayStart, 2_222.0, "steps", "goal-start"),
                record("w16d-boundary", "steps", dayStart, 20.0, "steps", "steps-start"),
                // Later today wins as latest day value.
                record("w16d-boundary", "step_goal", now.minusSeconds(3_600L).toEpochMilli(), 3_333.0, "steps", "goal-later"),
                record("w16d-boundary", "steps", now.minusSeconds(3_600L).toEpochMilli(), 50.0, "steps", "steps-later"),
                // Delayed delivery: measured yesterday 23:59:59.999 but received today 09:00 must stay yesterday.
                record("w16d-boundary", "step_goal", dayStart - 1L, 4_444.0, "steps", "goal-delayed",
                    receivedAt = dayStart + 9L * 3_600_000L),
                record("w16d-boundary", "steps", dayStart - 1L, 99.0, "steps", "steps-delayed",
                    receivedAt = dayStart + 9L * 3_600_000L),
                // Tomorrow exact midnight is excluded (cutoff is now + 60s; use next day's record far future).
                record("w16d-boundary", "step_goal", dayStart + 86_400_000L, 5_555.0, "steps", "goal-tomorrow"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-boundary"))
            val values = metrics(context, now)
            assertTrue("latest today's goal expected: ${values["Schrittziel"]}", values["Schrittziel"]!!.startsWith("3333"))
            assertTrue("latest today's steps expected: ${values["Schritte (Tageszähler)"]}",
                values["Schritte (Tageszähler)"]!!.startsWith("50"))
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun dst23And25HourDaysUseLocalCalendarDayStartNotFixed24Hours() {
        val previous = TimeZone.getDefault()
        val context = isolated("dst")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val store = DatabaseCanonicalObservationStore(context)
            // 23-hour spring-forward day 2026-03-29 in Berlin.
            val spring = LocalDate.of(2026, 3, 29)
            val springNow = spring.atTime(0, 30).atZone(zone).toInstant()
            val springStart = spring.atStartOfDay(zone).toInstant().toEpochMilli()
            // 23h45 before springNow is still on 2026-03-28; a fixed 24h window would wrongly include it.
            val oldSpringGoal = spring.minusDays(1).atTime(0, 45).atZone(zone).toInstant().toEpochMilli()
            val oldSpringSteps = spring.minusDays(1).atTime(0, 45).atZone(zone).toInstant().toEpochMilli()
            assertTrue(store.appendAtomic(listOf(
                record("w16d-dst-spring", "step_goal", oldSpringGoal, 1_111.0, "steps", "spring-old-goal"),
                record("w16d-dst-spring", "steps", oldSpringSteps, 10.0, "steps", "spring-old-steps"),
                record("w16d-dst-spring", "step_goal", springStart + 10L * 60_000L, 2_222.0, "steps", "spring-today-goal"),
                record("w16d-dst-spring", "steps", springStart + 10L * 60_000L, 20.0, "steps", "spring-today-steps"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-dst-spring"))
            val springValues = metrics(context, springNow)
            assertTrue("23h-day goal must be today's goal: ${springValues["Schrittziel"]}",
                springValues["Schrittziel"]!!.startsWith("2222"))
            assertTrue("23h-day steps must be today's steps: ${springValues["Schritte (Tageszähler)"]}",
                springValues["Schritte (Tageszähler)"]!!.startsWith("20"))

            // 25-hour fall-back day 2026-10-25 in Berlin.
            val fall = LocalDate.of(2026, 10, 25)
            val fallNow = fall.atTime(0, 30).atZone(zone).toInstant()
            val fallStart = fall.atStartOfDay(zone).toInstant().toEpochMilli()
            val oldFallGoal = fall.minusDays(1).atTime(0, 45).atZone(zone).toInstant().toEpochMilli()
            assertTrue(store.appendAtomic(listOf(
                record("w16d-dst-fall", "step_goal", oldFallGoal, 3_333.0, "steps", "fall-old-goal"),
                record("w16d-dst-fall", "step_goal", fallStart + 10L * 60_000L, 4_444.0, "steps", "fall-today-goal"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-dst-fall"))
            val fallValues = metrics(context, fallNow)
            assertTrue("25h-day goal must be today's goal: ${fallValues["Schrittziel"]}",
                fallValues["Schrittziel"]!!.startsWith("4444"))
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun multipleDevicesGoalsStayIsolatedAndOutOfOrderEventsUseLatestTimestamp() {
        val previous = TimeZone.getDefault()
        val context = isolated("multi-outoforder")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val date = LocalDate.of(2026, 12, 25)
            val now = date.atTime(12, 0).atZone(zone).toInstant()
            val start = date.atStartOfDay(zone).toInstant().toEpochMilli()
            val store = DatabaseCanonicalObservationStore(context)
            // Insert in non-chronological order; latest measured timestamp must win regardless of insert order.
            assertTrue(store.appendAtomic(listOf(
                record("w16d-multi-goal-a", "step_goal", start + 10L * 3_600_000L, 8_000.0, "steps", "a-late"),
                record("w16d-multi-goal-a", "step_goal", start + 5L * 3_600_000L, 7_000.0, "steps", "a-mid"),
                record("w16d-multi-goal-a", "step_goal", start, 6_000.0, "steps", "a-start"),
                record("w16d-multi-goal-b", "step_goal", start + 8L * 3_600_000L, 12_000.0, "steps", "b-goal"),
            )).committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-multi-goal-a"))
            val a = metrics(context, now)
            assertTrue("latest measured goal for device A: ${a["Schrittziel"]}",
                a["Schrittziel"]!!.startsWith("8000"))
            assertTrue(MeasurementDeviceSelectionStore.select(context, "w16d-multi-goal-b"))
            val b = metrics(context, now)
            assertTrue("device B must not inherit device A goal: ${b["Schrittziel"]}",
                b["Schrittziel"]!!.startsWith("12000"))
            assertEquals("Keine Messdaten", b["Schritte (Tageszähler)"])
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }
}

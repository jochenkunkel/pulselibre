package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

/**
 * Welle 16F.4 Q8.2: isolated production-reader parity/decision matrix proof. Uses real production readers and
 * synthetic isolated SQLite/preference roots only. No production data, hardware, energy or release claim.
 */
@RunWith(AndroidJUnit4::class)
class Wave16f4ReaderContractMatrixInstrumentedTest {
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
            val disk = "w16f4-reader-${root.name}-$name"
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
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "w16f4-reader-$label-").toFile()
        return IsolatedContext(base, root)
    }

    private fun record(
        device: String,
        metric: String,
        at: Long,
        value: Double,
        unit: String,
        sample: String,
        receivedAt: Long = at + 100L,
        sourceKind: GenericObservationSourceKind = GenericObservationSourceKind.LIVE,
        protocol: String = "garmin-realtime",
    ) = CanonicalObservationRecord(
        deviceId = device,
        metric = metric,
        measuredAtEpochMillis = at,
        value = value,
        unit = unit,
        sampleId = sample,
        receivedAtEpochMillis = receivedAt,
        provenance = GenericObservationProvenance(
            protocol = protocol,
            sourceKind = sourceKind,
            qualityCode = null,
            timeBasis = "TEST_RECEPTION_ALIGNED",
            schemaVersion = 1,
        ),
    )

    private fun r1Reading(at: Long, service: Int, fields: Map<String, Number>, receivedAt: Long = at): JSONObject =
        JSONObject()
            .put("schema", 1)
            .put("type", "reading")
            .put("received_at_utc", Instant.ofEpochMilli(receivedAt).toString())
            .put("service", service)
            .also { json -> fields.forEach { (key, value) -> json.put(key, value) } }

    private fun csvRows(csv: String): List<Map<String, String>> {
        val lines = csv.trim().lines()
        assertTrue(lines.isNotEmpty())
        val header = lines.first().trim('\uFEFF').split(',')
        assertEquals("device_id,metric,measured_at_utc,measured_at_epoch_ms,value,unit,sample_id,received_at_utc",
            lines.first().trim('\uFEFF'))
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val cols = line.split(',')
            header.indices.associate { header[it] to cols[it].trim('"') }
        }
    }

    private fun exportActual(context: Context, window: ExportWindow): String =
        ByteArrayOutputStream().also { out ->
            DatabaseUnifiedExportReadPort(context).write(out, window)
        }.toString(Charsets.UTF_8)

    private fun fitObservation(sample: String, atMs: Long, value: Double, sha: String) =
        FitHistoricalObservations.Observation(
            metric = FitHistoricalObservations.Metric.HEART_RATE,
            timestampEpochMillis = atMs,
            value = value,
            unit = FitHistoricalObservations.Metric.HEART_RATE.unit,
            sourceFileSha256 = sha,
            recordOrdinal = 1,
            globalMessageNumber = 20,
            fieldNumber = 3,
            quality = FitHistoricalObservations.Quality.PROFILE_VALID,
            idempotencyKey = sample,
            duplicateFingerprint = "fingerprint-$sample",
            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
        )

    @Test fun counterReset8000To200StaysDayMaximumThroughProductionReaders() {
        val previous = TimeZone.getDefault()
        val context = isolated("counter-reset")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val date = LocalDate.of(2026, 12, 25)
            val dayStart = date.atStartOfDay(zone).toInstant()
            val tomorrowStart = date.plusDays(1).atStartOfDay(zone).toInstant()
            val now = date.atTime(14, 0).atZone(zone).toInstant()
            val t8000 = date.atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
            val t200 = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            val t500 = date.atTime(13, 0).atZone(zone).toInstant().toEpochMilli()

            // Legacy R1 path: real event insert + production daily/trend readers.
            CirqaDatabase(context).use { db ->
                assertTrue(db.insertLine(r1Reading(t8000, 7, mapOf("steps" to 8000, "goal" to 8000)).toString()))
                assertTrue(db.insertLine(r1Reading(t200, 7, mapOf("steps" to 200, "goal" to 8000), receivedAt = t200 + 5_000L).toString()))
                assertTrue(db.insertLine(r1Reading(t500, 7, mapOf("steps" to 500, "goal" to 8000), receivedAt = t500 + 5_000L).toString()))
            }
            val legacyDaily = DatabaseDailyValueReadPort(context).read(
                DashboardMeasurement.STEPS, dayStart, tomorrowStart
            )
            assertEquals(setOf(8000.0, 200.0, 500.0), legacyDaily.map { it.second }.toSet())
            assertEquals(3, legacyDaily.size)
            val legacyTrend = DatabaseTrendCardReadPort(context).read(TrendCardReadRequest(
                historyStart = date.minusDays(7).atStartOfDay(zone).toInstant(),
                completeDaysEnd = dayStart,
                stepsWithTodayEnd = tomorrowStart,
                bandWeekStartMs = dayStart.toEpochMilli(),
                bandWeekEndMs = tomorrowStart.toEpochMilli(),
            ))
            assertEquals(8000.0,
                DailyAggregation.group(legacyTrend.stepsWithTodayRows, zone, steps = true)[date]!!, 0.0)

            // Canonical selected-device path: real store + production trend reader for the same reset sequence.
            val device = "w16f4-reset-device"
            assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
                record(device, "steps", t8000, 8000.0, "steps", "steps-8000"),
                record(device, "steps", t200, 200.0, "steps", "steps-200"),
                record(device, "steps", t500, 500.0, "steps", "steps-500"),
            )) }.committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))
            val canonicalTrend = DatabaseTrendCardReadPort(context).read(TrendCardReadRequest(
                historyStart = date.minusDays(7).atStartOfDay(zone).toInstant(),
                completeDaysEnd = dayStart,
                stepsWithTodayEnd = tomorrowStart,
                bandWeekStartMs = dayStart.toEpochMilli(),
                bandWeekEndMs = tomorrowStart.toEpochMilli(),
            ))
            assertEquals(setOf(8000.0, 200.0, 500.0), canonicalTrend.stepsWithTodayRows.map { it.second }.toSet())
            assertEquals(8000.0,
                DailyAggregation.group(canonicalTrend.stepsWithTodayRows, zone, steps = true)[date]!!, 0.0)
            val latestSteps = CirqaDashboardReader(context).read(now)
                .metrics.single { it.title == "Schritte (Tageszähler)" }
            assertTrue("dashboard remains latest reading (500), not the maximum: ${latestSteps.value}",
                latestSteps.value.startsWith("500"))
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun sameMillisecondIdenticalCanonicalEventsRemainTwoRowsAndExportInDeterministicOrder() {
        val previous = TimeZone.getDefault()
        val context = isolated("same-ms")
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val date = LocalDate.of(2026, 12, 25)
            val now = date.atTime(12, 0).atZone(zone).toInstant()
            val at = now.minusSeconds(600).toEpochMilli()
            val device = "w16f4-same-ms-device"
            val store = DatabaseCanonicalObservationStore(context)
            val report = store.appendAtomic(listOf(
                record(device, "heart_rate", at, 72.0, "bpm", "same-ms-a"),
                record(device, "heart_rate", at, 72.0, "bpm", "same-ms-b"),
            ))
            assertTrue(report.committed)
            assertEquals(2, report.persistedCount)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))

            val range = CirqaDatabase(context).use { db ->
                db.ensureHistoricalStoreCopied()
                CanonicalDeviceObservationReader(context).readRange(
                    db.readableDatabase, device, "heart_rate", at - 1L, at + 1L
                )
            }
            assertEquals(listOf("same-ms-a", "same-ms-b"), range.map { it.sampleId })
            assertEquals(listOf(72.0, 72.0), range.map { it.normalizedValue })
            assertEquals("72 bpm", CirqaDashboardReader(context).read(now)
                .metrics.single { it.title == "Herzfrequenz" }.value)

            val rows = csvRows(exportActual(context, ExportWindow(at - 1L, at + 2L)))
            assertEquals(listOf("same-ms-a", "same-ms-b"), rows.map { it["sample_id"] })
            assertEquals(listOf("heart_rate", "heart_rate"), rows.map { it["metric"] })
            assertEquals(listOf("bpm", "bpm"), rows.map { it["unit"] })
            assertEquals(listOf(device, device), rows.map { it["device_id"] })
            assertEquals("same timestamp tie keeps deterministic sample-id order", true,
                rows[0]["measured_at_epoch_ms"] == rows[1]["measured_at_epoch_ms"])
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun fitAndGenericOverlapAtSameTimestampUsesSampleIdTieBreakNotSourcePriority() {
        val baseMs = 1_800_000_000_000L
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))

            fun checkTie(device: String, fitSample: String, fitValue: Double, genericSample: String, genericValue: Double, expectFit: Boolean) {
                val context = isolated("fit-generic-$device")
                try {
                    val sha = (if (device.endsWith("fit")) "d" else "c").repeat(64)
                    CirqaDatabase(context).use { db ->
                        db.commitFitFile(
                            sourceSha256 = sha,
                            fileBytes = 256,
                            relativePath = "verified_fit/$sha.fit",
                            validatedAtEpochMillis = baseMs + 1_000L,
                            decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                            profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                            observations = listOf(fitObservation(fitSample, baseMs, fitValue, sha)),
                            deviceKey = device,
                        )
                        val store = DatabaseCanonicalObservationStore(context)
                        val report = store.appendAtomic(listOf(
                            record(device, "heart_rate", baseMs, genericValue, "bpm", genericSample),
                        ))
                        assertTrue(report.committed)
                    }
                    assertTrue(MeasurementDeviceSelectionStore.select(context, device))
                    val expectedValue = if (expectFit) fitValue else genericValue
                    val pulse = CirqaDashboardReader(context).read(Instant.ofEpochMilli(baseMs + 5_000L))
                        .metrics.single { it.title == "Herzfrequenz" }
                    assertTrue("dashboard tie must select by sample-id tie-break: ${pulse.value}/${pulse.note}",
                        pulse.value.startsWith(expectedValue.toInt().toString()))
                    if (expectFit) {
                        assertTrue("FIT origin must stay labelled FIT: ${pulse.note}", pulse.note.contains("FIT"))
                        assertFalse(pulse.note.contains("IMPORT"))
                    } else {
                        assertTrue("generic origin must stay labelled IMPORT: ${pulse.note}", pulse.note.contains("IMPORT"))
                    }
                    val page = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                        Instant.ofEpochMilli(baseMs - 1L), Instant.ofEpochMilli(baseMs + 1L),
                        metric = "heart_rate", limit = 100,
                    ))
                    assertEquals(setOf(HistoricalObservationSource.FIT, HistoricalObservationSource.GENERIC),
                        page.observations.map { it.source }.toSet())
                    val typed = FitHistoryReader(DatabaseFitHistoryReadPort(context)).readTyped(
                        Instant.ofEpochMilli(baseMs - 1L), Instant.ofEpochMilli(baseMs + 1L)
                    )
                    assertEquals(listOf(fitSample to HistoricalObservationSource.FIT),
                        typed.observations.map { it.sampleId to it.source })
                    val all = CirqaDatabase(context).use { db ->
                        db.ensureHistoricalStoreCopied()
                        CanonicalDeviceObservationReader(context).readRange(
                            db.readableDatabase, device, "heart_rate", baseMs - 1L, baseMs + 1L
                        )
                    }
                    assertEquals(setOf(HistoricalObservationSource.FIT, HistoricalObservationSource.GENERIC),
                        all.map { it.origin }.toSet())
                } finally {
                    MeasurementDeviceSelectionStore.clear(context)
                    context.cleanup()
                }
            }

            // Same timestamp: sample-id DESC wins; flipping which source has the higher sample id flips the winner,
            // proving there is no hidden source priority (open D3 reader-priority decision).
            checkTie("w16f4-tie-generic", "a-fit", 70.0, "zz-generic", 77.0, expectFit = false)
            checkTie("w16f4-tie-fit", "zz-fit", 71.0, "aa-generic", 78.0, expectFit = true)
        } finally { TimeZone.setDefault(previous) }
    }

    @Test fun timezoneSwitchRebucketsLocalDaysWithoutChangingAbsoluteTimestamps() {
        val previous = TimeZone.getDefault()
        val context = isolated("timezone-switch")
        try {
            val zoneBerlin = ZoneId.of("Europe/Berlin")
            val zoneNewYork = ZoneId.of("America/New_York")
            val atA = Instant.parse("2026-10-25T00:30:00Z") // Berlin 02:30 CEST on fall-back day; NY Oct 24 20:30 EDT
            val atB = Instant.parse("2026-10-25T23:30:00Z") // Berlin Oct 26 00:30 CET; NY Oct 25 19:30 EDT
            val device = "w16f4-timezone-device"
            assertTrue(DatabaseCanonicalObservationStore(context).use { it.appendAtomic(listOf(
                record(device, "steps", atA.toEpochMilli(), 1000.0, "steps", "tz-a"),
                record(device, "steps", atB.toEpochMilli(), 2000.0, "steps", "tz-b"),
            )) }.committed)
            assertTrue(MeasurementDeviceSelectionStore.select(context, device))
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val request = TrendCardReadRequest(
                historyStart = Instant.parse("2026-10-24T00:00:00Z"),
                completeDaysEnd = Instant.parse("2026-10-27T00:00:00Z"),
                stepsWithTodayEnd = Instant.parse("2026-10-27T00:00:00Z"),
                bandWeekStartMs = Instant.parse("2026-10-24T00:00:00Z").toEpochMilli(),
                bandWeekEndMs = Instant.parse("2026-10-27T00:00:00Z").toEpochMilli(),
            )
            val rows = DatabaseTrendCardReadPort(context).read(request).stepsWithTodayRows
            assertEquals(listOf(atA.toEpochMilli() to 1000.0, atB.toEpochMilli() to 2000.0),
                rows.map { it.first.toEpochMilli() to it.second })
            val inBerlin = DailyAggregation.group(rows, zoneBerlin, steps = true)
            val inNewYork = DailyAggregation.group(rows, zoneNewYork, steps = true)
            assertEquals(setOf(LocalDate.of(2026, 10, 25), LocalDate.of(2026, 10, 26)), inBerlin.keys)
            assertEquals(setOf(LocalDate.of(2026, 10, 24), LocalDate.of(2026, 10, 25)), inNewYork.keys)
            assertEquals(1000.0, inBerlin[LocalDate.of(2026, 10, 25)]!!, 0.0)
            assertEquals(2000.0, inBerlin[LocalDate.of(2026, 10, 26)]!!, 0.0)
            assertEquals(1000.0, inNewYork[LocalDate.of(2026, 10, 24)]!!, 0.0)
            assertEquals(2000.0, inNewYork[LocalDate.of(2026, 10, 25)]!!, 0.0)
            // Default timezone change must not mutate the persisted epoch values observed by the reader.
            TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"))
            val afterSwitch = DatabaseTrendCardReadPort(context).read(request).stepsWithTodayRows
            assertEquals(rows.map { it.first.toEpochMilli() to it.second },
                afterSwitch.map { it.first.toEpochMilli() to it.second })
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }

    @Test fun defaultDeviceAndExplicitSelectionKeepReaderSourcesIsolated() {
        val context = isolated("selection-priority")
        val previous = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val zone = ZoneId.of("Europe/Berlin")
            val now = LocalDate.of(2026, 12, 25).atTime(12, 0).atZone(zone).toInstant()
            val legacyAt = now.minusSeconds(90).toEpochMilli()
            CirqaDatabase(context).use { db ->
                assertTrue(db.insertLine(r1Reading(legacyAt, 6, mapOf("bpm" to 72)).toString()))
            }
            val deviceA = "w16f4-select-a"
            val deviceB = "w16f4-select-b"
            val store = DatabaseCanonicalObservationStore(context)
            assertTrue(store.appendAtomic(listOf(
                record(deviceA, "heart_rate", now.minusSeconds(60).toEpochMilli(), 80.0, "bpm", "sel-a"),
                record(deviceB, "heart_rate", now.minusSeconds(50).toEpochMilli(), 88.0, "bpm", "sel-b"),
            )).committed)

            assertNull("default path is CIRQA legacy, not canonical", CirqaDashboardReader(context).read(now).canonicalDeviceId)
            val defaultPulse = CirqaDashboardReader(context).read(now).metrics.single { it.title == "Herzfrequenz" }
            assertEquals("72 bpm", defaultPulse.value)
            assertTrue(defaultPulse.note.contains("CIRQA-Service 6"))

            assertTrue(MeasurementDeviceSelectionStore.select(context, deviceA))
            val a = CirqaDashboardReader(context).read(now)
            assertEquals(deviceA, a.canonicalDeviceId)
            assertEquals("80 bpm", a.metrics.single { it.title == "Herzfrequenz" }.value)
            assertTrue(a.metrics.single { it.title == "Herzfrequenz" }.note.contains(deviceA))
            assertFalse(a.metrics.single { it.title == "Herzfrequenz" }.value.contains("72"))

            assertTrue(MeasurementDeviceSelectionStore.select(context, deviceB))
            val b = CirqaDashboardReader(context).read(now)
            assertEquals(deviceB, b.canonicalDeviceId)
            assertEquals("88 bpm", b.metrics.single { it.title == "Herzfrequenz" }.value)
            assertFalse(b.metrics.single { it.title == "Herzfrequenz" }.note.contains(deviceA))

            assertTrue(MeasurementDeviceSelectionStore.clear(context))
            val back = CirqaDashboardReader(context).read(now)
            assertNull(back.canonicalDeviceId)
            assertEquals("72 bpm", back.metrics.single { it.title == "Herzfrequenz" }.value)
        } finally {
            MeasurementDeviceSelectionStore.clear(context)
            TimeZone.setDefault(previous)
            context.cleanup()
        }
    }
}

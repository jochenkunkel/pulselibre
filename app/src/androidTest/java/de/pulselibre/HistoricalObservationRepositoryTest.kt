package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.time.Instant

@RunWith(AndroidJUnit4::class)
class HistoricalObservationRepositoryTest {
    @Test fun pagesCanonicalObservationsWithStableOrderAndOptionalProvenance() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "observation-repository-test-").toFile()
        val context = isolatedContext(base, root)
        val sha = "a".repeat(64)
        val start = Instant.ofEpochMilli(1_000)
        val end = Instant.ofEpochMilli(4_000)
        try {
            CirqaDatabase(context).use { database ->
                assertEquals(3, database.commitFitFile(
                    sourceSha256 = sha,
                    fileBytes = 128,
                    relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        observation(
                            sha, "hr-a", 1_000, 70.0, ordinal = 1,
                            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
                        ),
                        observation(
                            sha, "hr-b", 2_000, 72.0, ordinal = 2,
                            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
                        ),
                        observation(
                            sha, "hr-c", 2_000, 73.0, ordinal = 3,
                            timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
                        )
                    ),
                    deviceKey = "repository-test-device"
                ))
            }

            val repository = HistoricalObservationRepository(context)
            assertEquals(3L, repository.count(HistoricalObservationCountQuery(
                startInclusive = start,
                endExclusive = end,
                metric = "heart_rate",
                deviceId = "repository-test-device"
            )))
            val first = repository.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                metric = "heart_rate",
                deviceId = "repository-test-device",
                limit = 2
            ))
            assertEquals(listOf("hr-a", "hr-b"), first.observations.map { it.sampleId })
            assertEquals("heart_rate", first.observations.first().metric)
            assertEquals("bpm", first.observations.first().unit)
            assertEquals(sha, first.observations.first().provenance?.sourceFileSha256)
            assertEquals(1, first.observations.first().provenance?.recordOrdinal)
            assertEquals(HistoricalObservationSource.FIT, first.observations.first().source)
            assertEquals(HistoricalObservationQuality.PROFILE_VALID, first.observations.first().qualityKind)
            assertEquals(HistoricalObservationUnitKind.BEATS_PER_MINUTE, first.observations.first().unitKind)
            assertEquals(HistoricalObservationValueKind.GAUGE, first.observations.first().valueKind)
            assertNotNull(first.next)

            val fitOnly = repository.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                deviceId = "repository-test-device",
                metrics = setOf("heart_rate", "spo2"),
                source = HistoricalObservationSource.FIT
            ))
            assertEquals(listOf("hr-a", "hr-b", "hr-c"), fitOnly.observations.map { it.sampleId })
            assertTrue(fitOnly.observations.all { it.source == HistoricalObservationSource.FIT })

            val second = repository.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                metric = "heart_rate",
                deviceId = "repository-test-device",
                limit = 2,
                after = first.next
            ))
            assertEquals(listOf("hr-c"), second.observations.map { it.sampleId })
            assertNull(second.next)
            assertEquals(Instant.ofEpochMilli(2_000), second.observations.single().measuredAt)
            assertEquals(
                first.observations.size.toLong() + second.observations.size.toLong(),
                repository.count(HistoricalObservationCountQuery(start, end, "heart_rate", "repository-test-device"))
            )

            val latest = repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "repository-test-device"
            ))
            assertEquals("hr-c", latest?.sampleId)
            assertEquals(sha, latest?.sourceId)
            assertEquals(HistoricalObservationSource.FIT, latest?.source)
            assertEquals(HistoricalObservationQuality.PROFILE_VALID, latest?.qualityKind)
            assertEquals(HistoricalObservationUnitKind.BEATS_PER_MINUTE, latest?.unitKind)
            assertEquals(HistoricalObservationValueKind.GAUGE, latest?.valueKind)
            assertEquals(HistoricalObservationTimeBasis.FIT_DIRECT, latest?.timeBasis)
            assertNull(repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "repository-test-device",
                source = HistoricalObservationSource.UNATTRIBUTED
            )))
            assertEquals("hr-a", repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "repository-test-device",
                beforeEpochMillisExclusive = 2_000,
                source = HistoricalObservationSource.FIT
            ))?.sampleId)
            assertNull(repository.latest(LatestHistoricalObservationQuery(
                metric = "heart_rate",
                deviceId = "repository-test-device",
                beforeEpochMillisExclusive = 1_000
            )))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun includesRowsWithoutFitProvenanceAndUsesHalfOpenTimeWindows() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "observation-repository-legacy-").toFile()
        val context = isolatedContext(base, root)
        try {
            LocalReadingStore(context).use { store ->
                store.commitBatch("legacy-device", listOf(
                    RawExportRecord("legacy-device", "heart_rate", 2_000, 68.0, "bpm", "legacy-sample"),
                    RawExportRecord("legacy-device", "heart_rate", 3_000, 69.0, "bpm", "end-boundary")
                ))
            }
            val page = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(2_000),
                endExclusive = Instant.ofEpochMilli(3_000),
                deviceId = "legacy-device"
            ))
            assertEquals(1, page.observations.size)
            assertEquals("legacy-sample", page.observations.single().sampleId)
            assertNull(page.observations.single().provenance)
            assertTrue(page.next == null)
            val unattributed = HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(2_000),
                endExclusive = Instant.ofEpochMilli(3_000),
                deviceId = "legacy-device",
                source = HistoricalObservationSource.UNATTRIBUTED
            ))
            assertEquals(listOf("legacy-sample"), unattributed.observations.map { it.sampleId })
            assertTrue(unattributed.observations.all { it.source == HistoricalObservationSource.UNATTRIBUTED })
            assertTrue(HistoricalObservationRepository(context).read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(2_000),
                endExclusive = Instant.ofEpochMilli(3_000),
                deviceId = "legacy-device",
                source = HistoricalObservationSource.FIT
            )).observations.isEmpty())
            assertEquals(1L, HistoricalObservationRepository(context).count(HistoricalObservationCountQuery(
                startInclusive = Instant.ofEpochMilli(2_000),
                endExclusive = Instant.ofEpochMilli(3_000),
                deviceId = "legacy-device"
            )))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun multiDeviceMultiMetricSameTimestampCursorPagesWithoutLossOrMetadataDrift() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "observation-stable-cursor-").toFile()
        val context = isolatedContext(base, root)
        val shaA = "1".repeat(64)
        val shaB = "2".repeat(64)
        val at = 2_000L
        try {
            // Legacy store data must exist before the first canonical migration/commit (production migration order).
            LocalReadingStore(context).use { store ->
                store.commitBatch("dev-c", listOf(
                    RawExportRecord("dev-c", "heart_rate", at, 68.0, "bpm", "legacy-hr")
                ))
            }
            CirqaDatabase(context).use { database ->
                fun obs(
                    sha: String, key: String, metric: FitHistoricalObservations.Metric, value: Double, ordinal: Int,
                    origin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT,
                ) = FitHistoricalObservations.Observation(
                    metric = metric,
                    timestampEpochMillis = at,
                    value = value,
                    unit = metric.unit,
                    sourceFileSha256 = sha,
                    recordOrdinal = ordinal,
                    globalMessageNumber = if (metric == FitHistoricalObservations.Metric.HEART_RATE) 20 else 55,
                    fieldNumber = if (metric == FitHistoricalObservations.Metric.HEART_RATE) 3 else 0,
                    quality = FitHistoricalObservations.Quality.PROFILE_VALID,
                    timestampOrigin = origin,
                    idempotencyKey = key,
                    duplicateFingerprint = "fp-$key",
                )
                assertTrue(database.commitFitFile(
                    sourceSha256 = shaA, fileBytes = 100, relativePath = "verified_fit/$shaA.fit",
                    validatedAtEpochMillis = 10_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(shaA, "a-hr-1", FitHistoricalObservations.Metric.HEART_RATE, 70.0, 1),
                        obs(shaA, "a-hr-2", FitHistoricalObservations.Metric.HEART_RATE, 71.0, 2),
                        obs(shaA, "a-speed", FitHistoricalObservations.Metric.SPEED, 2.5, 3,
                            origin = FitHistoricalObservations.TimestampOrigin.RECONSTRUCTED_COMPRESSED),
                    ),
                    deviceKey = "dev-a",
                ) > 0)
                assertTrue(database.commitFitFile(
                    sourceSha256 = shaB, fileBytes = 120, relativePath = "verified_fit/$shaB.fit",
                    validatedAtEpochMillis = 11_000,
                    decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(
                        obs(shaB, "b-hr", FitHistoricalObservations.Metric.HEART_RATE, 69.0, 1),
                    ),
                    deviceKey = "dev-b",
                ) > 0)
            }

            val repository = HistoricalObservationRepository(context)
            val query = HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(at),
                endExclusive = Instant.ofEpochMilli(at + 1),
                limit = 2,
            )
            val pages = ArrayList<HistoricalObservationPage>()
            val all = ArrayList<HistoricalObservation>()
            var cursor: HistoricalObservationQuery.Cursor? = null
            do {
                val page = repository.read(if (cursor == null) query else query.copy(after = cursor))
                pages += page
                all += page.observations
                cursor = page.next
                assertEquals("repository does not claim an unimplemented pinned snapshot", null, page.snapshotVersion)
            } while (cursor != null)
            val expectedOrder = listOf("a-hr-1", "a-hr-2", "a-speed", "b-hr", "legacy-hr")
            assertEquals("stable lexicographic cursor order across pages", expectedOrder, all.map { it.sampleId })
            assertEquals("cursor pages reconstruct exact total count", 5L, repository.count(
                HistoricalObservationCountQuery(Instant.ofEpochMilli(at), Instant.ofEpochMilli(at + 1))
            ))
            assertEquals("first page is truncated with cursor", 2, pages[0].observations.size)
            assertEquals("last page exposes no cursor when exhausted", null, pages.last().next)
            assertEquals("truncated cursor matches last returned row fields",
                HistoricalObservationQuery.Cursor(at, "dev-a", "heart_rate", "a-hr-2"), pages[0].next)
            // Metadata and contract conversions preserve every field for FIT and unattributed rows.
            val byId = all.associateBy { it.sampleId }
            assertEquals(70.0, byId.getValue("a-hr-1").value, 0.0)
            assertEquals("bpm", byId.getValue("a-hr-1").unit)
            assertEquals("dev-a", byId.getValue("a-hr-1").deviceId)
            assertEquals(shaA, byId.getValue("a-hr-1").sourceId)
            assertEquals(HistoricalObservationSource.FIT, byId.getValue("a-hr-1").source)
            assertEquals(HistoricalObservationQuality.PROFILE_VALID, byId.getValue("a-hr-1").qualityKind)
            assertEquals(HistoricalObservationTimeBasis.FIT_DIRECT, byId.getValue("a-hr-1").timeBasis)
            assertEquals(HistoricalObservationTimeBasis.FIT_RECONSTRUCTED, byId.getValue("a-speed").timeBasis)
            assertEquals(HistoricalObservationQuality.PROFILE_VALID, byId.getValue("a-speed").qualityKind)
            assertEquals(ObservationMetadataAvailability.PROVEN, byId.getValue("a-hr-1").provenanceAvailability)
            assertEquals(ObservationMetadataAvailability.PROVEN, byId.getValue("a-hr-1").sampleIdAvailability)
            assertEquals(ObservationMetadataAvailability.UNAVAILABLE, byId.getValue("legacy-hr").provenanceAvailability)
            assertEquals(ObservationMetadataAvailability.UNAVAILABLE, byId.getValue("legacy-hr").qualityAvailability)
            assertEquals(HistoricalObservationSource.UNATTRIBUTED, byId.getValue("legacy-hr").source)
            assertEquals(ObservationMetadataAvailability.PROVEN, byId.getValue("legacy-hr").deviceIdAvailability)

            val fitTwoMetrics = repository.read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(at), endExclusive = Instant.ofEpochMilli(at + 1),
                metrics = setOf("speed", "heart_rate"), source = HistoricalObservationSource.FIT, limit = 10
            ))
            assertEquals(listOf("a-hr-1", "a-hr-2", "a-speed", "b-hr"), fitTwoMetrics.observations.map { it.sampleId })
            assertTrue(fitTwoMetrics.observations.all { it.source == HistoricalObservationSource.FIT })
            val legacyOnly = repository.read(HistoricalObservationQuery(
                startInclusive = Instant.ofEpochMilli(at), endExclusive = Instant.ofEpochMilli(at + 1),
                source = HistoricalObservationSource.UNATTRIBUTED
            ))
            assertEquals(listOf("legacy-hr"), legacyOnly.observations.map { it.sampleId })
            assertNull("exact page size without extra row has no cursor", legacyOnly.next)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun replayStaysInactiveUntilExplicitDigestValidatedActivationAndCanRollBack() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-generation-replay-").toFile()
        val context = isolatedContext(base, root)
        val sha = "c".repeat(64)
        val start = Instant.ofEpochMilli(1_000)
        val end = Instant.ofEpochMilli(3_000)
        try {
            val original = observation(sha, "stable-sample", 2_000, 70.0, ordinal = 1)
            val replayed = original.copy(value = 75.0)
            val originalField = FitHistoricalObservations.DecodedField(
                sourceFileSha256 = sha, recordOrdinal = 1, globalMessageNumber = 20,
                fieldNumber = 3, fieldKind = "STANDARD", baseTypeCode = 2, fieldSize = 1,
                developerDataIndex = null, bigEndian = false, rawBytes = byteArrayOf(70),
                timestampEpochMillis = 2_000, timestampOrigin = FitHistoricalObservations.TimestampOrigin.DIRECT
            )
            val replayedField = originalField.copy(rawBytes = byteArrayOf(75))
            val replayGenerationId = CirqaDatabase(context).use { database ->
                database.commitFitFile(
                    sourceSha256 = sha,
                    fileBytes = 128,
                    relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000,
                    decoderVersion = "decoder-v1",
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = listOf(original),
                    deviceMetadata = emptyList(),
                    unmappedFields = emptyList(),
                    deviceKey = "replay-test-device",
                    decodedFields = listOf(originalField)
                )
                database.storeFitDecoderReplay(
                    sourceSha256 = sha,
                    decoderVersion = "decoder-v2",
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    replayedAtEpochMillis = 20_000,
                    observations = listOf(replayed),
                    deviceKey = "replay-test-device",
                    decodedFields = listOf(replayedField)
                )
            }

            val repository = HistoricalObservationRepository(context)
            fun activeValue() = repository.read(HistoricalObservationQuery(
                startInclusive = start,
                endExclusive = end,
                deviceId = "replay-test-device"
            )).observations.single().value
            assertEquals(70.0, activeValue(), 0.0)
            CirqaDatabase(context).use { database ->
                assertEquals(replayGenerationId, database.storeFitDecoderReplay(
                    sourceSha256 = sha,
                    decoderVersion = "decoder-v2",
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    replayedAtEpochMillis = 30_000,
                    observations = listOf(replayed),
                    deviceKey = "replay-test-device",
                    decodedFields = listOf(replayedField)
                ))
                assertEquals(1L, database.readableDatabase.rawQuery(
                    "SELECT decoded_field_count FROM fit_decoder_generations WHERE generation_id = ?",
                    arrayOf(replayGenerationId)
                ).use { assertTrue(it.moveToFirst()); it.getLong(0) })
            }
            assertEquals(70.0, activeValue(), 0.0)

            CirqaDatabase(context).use { database ->
                try {
                    database.activateFitDecoderGeneration("d".repeat(64), replayGenerationId)
                    throw AssertionError("activation must reject a generation from another source")
                } catch (_: IllegalStateException) {
                    // Expected; rejected activation must leave the active projection unchanged.
                }
                assertEquals(70.0, activeValue(), 0.0)
                database.activateFitDecoderGeneration(sha, replayGenerationId)
            }

            assertEquals(75.0, activeValue(), 0.0)

            // Explicit activation is symmetric: the immutable original generation stays a rollback target.
            val originalGenerationId = FitDecoderGeneration.id(
                sha, "decoder-v1", FitHistoricalObservations.PROFILE_VERSION
            )
            CirqaDatabase(context).use { database ->
                database.activateFitDecoderGeneration(sha, originalGenerationId)
            }
            assertEquals(70.0, activeValue(), 0.0)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun unchangedSampleCanBeReimportedByNewDecoderWithoutRewritingOriginalProvenance() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-version-reimport-").toFile()
        val context = isolatedContext(base, root)
        val sha = "e".repeat(64)
        val sample = observation(sha, "versioned-sample", 2_000, 70.0, ordinal = 1)
        try {
            CirqaDatabase(context).use { database ->
                fun commit(version: String, row: FitHistoricalObservations.Observation) =
                    database.commitFitFile(sha, 128, "verified_fit/$sha.fit", 10_000, version,
                        FitHistoricalObservations.PROFILE_VERSION, listOf(row), emptyList(),
                        emptyList(), "version-test-device")
                commit("2", sample)
                commit("3", sample)
                commit("3", sample)
                database.readableDatabase.rawQuery(
                    "SELECT decoder_version FROM fit_observation_provenance WHERE sample_id = ?",
                    arrayOf("versioned-sample")
                ).use { row ->
                    assertTrue(row.moveToFirst())
                    assertEquals("2", row.getString(0))
                }
                assertEquals(1L, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE sample_id = ?",
                    arrayOf("versioned-sample")
                ).use { row -> assertTrue(row.moveToFirst()); row.getLong(0) })
                try {
                    commit("3", sample.copy(timestampEpochMillis = 3_000))
                    throw AssertionError("conflicting sample time must be rejected")
                } catch (_: IllegalStateException) {
                    // Existing canonical sample and provenance remain unchanged.
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun compressedOnlyDefinitionImportsAndReimportsIntoSqliteIdempotently() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-compressed-import-").toFile()
        val context = isolatedContext(base, root)
        val bytes = compressedFitFile()
        val sha = sha256(bytes)
        try {
            val decoded = requireNotNull(FitHistoricalObservations.decode(bytes))
            assertEquals(2, decoded.observations.size)
            CirqaDatabase(context).use { database ->
                repeat(2) {
                    database.commitFitFile(
                        sourceSha256 = sha, fileBytes = bytes.size.toLong(),
                        relativePath = "verified_fit/$sha.fit", validatedAtEpochMillis = 10_000,
                        decoderVersion = FitHistoricalObservations.DECODER_VERSION,
                        profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                        observations = decoded.observations, deviceMetadata = decoded.deviceMetadata,
                        unmappedFields = emptyList(), deviceKey = "compressed-import-test",
                        decodedFields = decoded.decodedFields
                    )
                }
                assertEquals(2L, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM observations WHERE device_id = ?",
                    arrayOf("compressed-import-test")
                ).use { row -> assertTrue(row.moveToFirst()); row.getLong(0) })
                assertEquals(2L, database.readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM fit_observation_provenance WHERE source_sha256 = ?",
                    arrayOf(sha)
                ).use { row -> assertTrue(row.moveToFirst()); row.getLong(0) })
                database.readableDatabase.rawQuery(
                    """SELECT measured_at_ms, timestamp_origin FROM fit_generation_observations
                       WHERE generation_id = ? ORDER BY record_ordinal""",
                    arrayOf(FitDecoderGeneration.id(sha, FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION))
                ).use { row ->
                    assertTrue(row.moveToFirst())
                    assertEquals((0x4000001eL + 631_065_600L) * 1000, row.getLong(0))
                    assertEquals("DIRECT", row.getString(1))
                    assertTrue(row.moveToNext())
                    assertEquals((0x40000021L + 631_065_600L) * 1000, row.getLong(0))
                    assertEquals("RECONSTRUCTED_COMPRESSED", row.getString(1))
                    assertTrue(!row.moveToNext())
                }
                database.readableDatabase.rawQuery(
                    "SELECT DISTINCT decoder_version, quality FROM fit_observation_provenance WHERE source_sha256 = ?",
                    arrayOf(sha)
                ).use { row ->
                    assertTrue(row.moveToFirst())
                    assertEquals(FitHistoricalObservations.DECODER_VERSION, row.getString(0))
                    assertEquals("PROFILE_VALID", row.getString(1))
                    assertTrue(!row.moveToNext())
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun verifiedByteReplayMustMatchARegisteredSourceAndDoesNotAutoActivate() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "fit-verified-replay-").toFile()
        val context = isolatedContext(base, root)
        val bytes = emptyFitFile()
        val sha = sha256(bytes)
        val device = "verified-replay-test"
        try {
            CirqaDatabase(context).use { database ->
                database.commitFitFile(
                    sourceSha256 = sha,
                    fileBytes = bytes.size.toLong(),
                    relativePath = "verified_fit/$sha.fit",
                    validatedAtEpochMillis = 10_000,
                    decoderVersion = "decoder-before-replay",
                    profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                    observations = emptyList(),
                    deviceMetadata = emptyList(),
                    unmappedFields = emptyList(),
                    deviceKey = device
                )
                val originalActive = database.readableDatabase.rawQuery(
                    "SELECT generation_id FROM fit_active_generations WHERE source_sha256 = ?",
                    arrayOf(sha)
                ).use { assertTrue(it.moveToFirst()); it.getString(0) }

                val replayId = database.replayVerifiedFitSource(
                    sourceBytes = bytes,
                    replayedAtEpochMillis = 20_000,
                    deviceKey = device
                )
                assertEquals(
                    FitDecoderGeneration.id(
                        sha, FitHistoricalObservations.DECODER_VERSION,
                        FitHistoricalObservations.PROFILE_VERSION
                    ),
                    replayId
                )
                assertNotEquals(originalActive, replayId)
                assertEquals(originalActive, database.readableDatabase.rawQuery(
                    "SELECT generation_id FROM fit_active_generations WHERE source_sha256 = ?",
                    arrayOf(sha)
                ).use { assertTrue(it.moveToFirst()); it.getString(0) })

                val corrupt = bytes.clone().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
                try {
                    database.replayVerifiedFitSource(corrupt, 30_000, device)
                    throw AssertionError("corrupt FIT bytes must be rejected")
                } catch (_: IllegalStateException) {
                    // Expected: envelope/CRC validation fails before any DB write.
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun canonicalLatestRejectsInvalidNewestAndNeverFallsBackToOlderValidValue() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "canonical-latest-contract-").toFile()
        val context = isolatedContext(base, root)
        try {
            val store = DatabaseCanonicalObservationStore(context)
            val olderValid = CanonicalObservationRecord(
                "device-latest", "heart_rate", 1_000L, 70.0, "bpm", "old-valid", 1_100L
            )
            val invalidNewest = CanonicalObservationRecord(
                "device-latest", "heart_rate", 2_000L, 71.0, "furlongs", "bad-newest", 2_100L
            )
            assertTrue(store.appendAtomic(listOf(olderValid, invalidNewest)).committed)
            CirqaDatabase(context).use { database ->
                val diagnostics = ArrayList<MeasurementRejectionDiagnostic>()
                val reader = CanonicalDeviceObservationReader(context, rejectionObserver = { diagnostics += it })
                val db = database.readableDatabase
                assertNull("latest must not silently show an older value when newest row is invalid",
                    reader.latest(db, "device-latest", "heart_rate"))
                assertTrue(diagnostics.any {
                    it.metric == "heart_rate" &&
                        it.rejection == MeasurementAnalysisRejection.UNKNOWN_UNIT && it.count == 1
                })
                // Explicit range reads still exclude the invalid row and preserve the admitted older value.
                val range = reader.readRange(db, "device-latest", "heart_rate", 1_000L, 2_001L)
                assertEquals(listOf("old-valid"), range.map { it.sampleId })
                val rawLatest = HistoricalObservationRepository(context).latest(
                    LatestHistoricalObservationQuery("heart_rate", deviceId = "device-latest")
                )
                assertEquals("bad-newest", rawLatest?.sampleId)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun observation(
        sha: String,
        id: String,
        timestamp: Long,
        value: Double,
        ordinal: Int,
        timestampOrigin: FitHistoricalObservations.TimestampOrigin = FitHistoricalObservations.TimestampOrigin.UNKNOWN
    ) = FitHistoricalObservations.Observation(
        metric = FitHistoricalObservations.Metric.HEART_RATE,
        timestampEpochMillis = timestamp,
        value = value,
        unit = "bpm",
        sourceFileSha256 = sha,
        recordOrdinal = ordinal,
        globalMessageNumber = 20,
        fieldNumber = 3,
        quality = FitHistoricalObservations.Quality.PROFILE_VALID,
        timestampOrigin = timestampOrigin,
        idempotencyKey = id,
        duplicateFingerprint = "fingerprint-$id"
    )

    private fun isolatedContext(base: Context, root: File) = object : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name).also { it.parentFile?.mkdirs() }
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?
        ): SQLiteDatabase = openOrCreateDatabase(name, mode, factory, null)
        override fun openOrCreateDatabase(
            name: String,
            mode: Int,
            factory: SQLiteDatabase.CursorFactory?,
            errorHandler: DatabaseErrorHandler?
        ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
    }

    private fun compressedFitFile(): ByteArray {
        val data = byteArrayOf(
            0x40, 0, 0, 20, 0, 2, 253.toByte(), 4, 0x86.toByte(), 3, 1, 2,
            0, 0x1e, 0, 0, 0x40, 70,
            0x41, 0, 0, 20, 0, 1, 3, 1, 2,
            0xa1.toByte(), 71
        )
        val file = ByteArray(14 + data.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        file[4] = data.size.toByte()
        ".FIT".toByteArray().copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        data.copyInto(file, 14)
        val crc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.size - 2] = crc.toByte()
        file[file.lastIndex] = (crc ushr 8).toByte()
        return file
    }

    private fun emptyFitFile(): ByteArray {
        val file = ByteArray(16)
        file[0] = 14
        file[1] = 0x20
        file[2] = 0x64
        ".FIT".toByteArray().copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        val crc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.size - 2] = crc.toByte()
        file[file.size - 1] = (crc ushr 8).toByte()
        return file
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

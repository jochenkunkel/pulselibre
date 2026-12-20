package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.os.Debug
import android.app.ActivityManager
import android.database.sqlite.SQLiteDatabase
import android.database.DatabaseErrorHandler
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis
import kotlin.system.measureNanoTime

/**
 * Isolated contract prototype for #1197 AP04.05. It deliberately owns only prefixed test tables;
 * production schema creation and activation are not part of this test or its PR.
 *
 * Each staged segment is a bounded replacement fragment, never a second complete database. A
 * single SQL statement selects the published head and its rows, so readers cannot mix versions.
 */
@RunWith(AndroidJUnit4::class)
class VersionedProjectionStagePublishTest {
    private lateinit var context: Context
    private lateinit var testRoot: File
    private lateinit var file: File
    private lateinit var db: SQLiteDatabase
    private lateinit var store: Prototype

    private data class Row(val segment: Int, val source: String, val sample: String, val value: Int, val duplicate: Boolean)
    private data class Target(val sourceRevision: Long, val restoreRevision: Long, val retentionRevision: Long)
    private data class ReadSnapshot(val version: Long, val restoreRevision: Long, val retentionRevision: Long)

    @Before fun open() {
        context = ApplicationProvider.getApplicationContext()
        testRoot = File(context.cacheDir, "projection-stage-${UUID.randomUUID()}").apply { check(mkdirs()) }
        file = File(testRoot, "projection.db")
        db = SQLiteDatabase.openOrCreateDatabase(file, null)
        assertTrue("prototype requires WAL for readers concurrent with publish", db.enableWriteAheadLogging())
        store = Prototype(db)
        store.createSchema()
    }

    @After fun close() {
        if (::db.isInitialized && db.isOpen) db.close()
        if (::testRoot.isInitialized) testRoot.deleteRecursively()
    }

    @Test fun stageIsInvisibleUntilAtomicPublishAndMatchesFullReferenceAcrossOverlappingSources() {
        val old = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "untouched", 70, false)))
        store.installBase(old)
        val target = reference(listOf(
            Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false),
            Row(1, "b", "new", 61, false), Row(2, "c", "untouched", 70, false)
        ))
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        val timing = store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 1)

        assertEquals(old, store.read()) // staged rows remain hidden
        store.addLive("live-before", 99)
        assertTrue(store.read().any { it.sample == "live-before" })
        assertEquals(1, timing.maxRowsPerTransaction)
        assertEquals(3, timing.transactions)
        assertTrue(timing.maxTransactionMicros >= 0)
        assertEquals(old, store.read().filter { it.source != "live" })

        val published = store.publish(job)
        assertTrue(published.published)
        assertTrue("final publication transaction must remain below the bounded smoke threshold", published.finalCommitMicros < 100_000)
        assertEquals(target, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "live-before" })
        assertFalse(store.read().single { it.sample == "same" && it.source == "a" }.duplicate)
        assertTrue(store.read().single { it.sample == "same" && it.source == "b" }.duplicate)
        assertEquals(target, reference(target))
    }

    @Test fun twoSegmentsPublishAtomicallyAndPinnedLogicalReadsKeepOneVersion() {
        val old = reference(listOf(
            Row(1, "a", "one-old", 10, false), Row(2, "b", "two-old", 20, false),
            Row(3, "c", "three-kept", 30, false)
        ))
        val target = reference(listOf(
            Row(1, "a", "one-new", 11, false), // changed
            Row(3, "c", "three-new", 31, false) // changed; segment 2 is intentionally empty
        ))
        store.installBase(old)
        val snapshot = store.snapshot()
        val oldCounts = old.groupingBy { it.segment }.eachCount().mapValues { it.value.toLong() }
        assertEquals(oldCounts, store.countsBySegmentAt(snapshot))
        val job = store.begin(Target(2, 0, 0), mapOf(
            1 to target.filter { it.segment == 1 },
            2 to emptyList(),
            3 to target.filter { it.segment == 3 }
        ))
        store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 1)
        store.stage(job, 2, emptyList(), batchSize = 1)
        store.stage(job, 3, target.filter { it.segment == 3 }, batchSize = 1)

        // Head rows are prepared in an unpublished version. Every reader still sees all old segments.
        store.preparePublish(job, headBatchSize = 1)
        assertEquals(old, store.read())
        assertEquals(old.size.toLong(), store.countAt(snapshot))
        assertEquals(oldCounts, store.countsBySegmentAt(snapshot))
        assertEquals(old, store.readAt(snapshot))

        val published = store.publish(job)
        assertTrue(published.published)
        assertEquals(old, store.readAt(snapshot))
        assertEquals(old.size.toLong(), store.countAt(snapshot))
        assertEquals(oldCounts, store.countsBySegmentAt(snapshot))
        assertEquals(target, store.read())
        assertEquals(target.size.toLong(), store.countAt(store.snapshot()))
        val targetCounts = target.groupingBy { it.segment }.eachCount().mapValues { it.value.toLong() }
        assertEquals(mapOf(1 to 1L, 3 to 1L), targetCounts)
        assertEquals(targetCounts, store.countsBySegmentAt(store.snapshot()))
        assertEquals(1L, store.publishedVersion())
    }

    @Test fun sealedAndPublishedSegmentsRejectMutationAndPreserveDigest() {
        val base = reference(listOf(Row(1, "a", "base", 1, false)))
        val target = reference(listOf(Row(1, "a", "base", 1, false), Row(1, "b", "new", 2, false)))
        store.installBase(base)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        store.stage(job, 1, target, batchSize = 1)
        val durableDigest = store.segmentDigest(job, 1)

        val stageAfterSeal = runCatching { store.stage(job, 1, target, batchSize = 1) }
        assertTrue("sealed stage call must be a read-only idempotent no-op", stageAfterSeal.isSuccess)
        assertEquals(durableDigest, store.segmentDigest(job, 1))
        val directMutation = runCatching {
            db.execSQL("UPDATE proto_stage SET value=9 WHERE job=? AND sample='new'", arrayOf(job))
        }
        assertTrue("SQLite must reject direct updates to sealed rows", directMutation.isFailure)
        assertEquals(durableDigest, store.segmentDigest(job, 1))

        assertTrue(store.publish(job).published)
        val publishedRows = store.read()
        val postPublishInsert = runCatching {
            db.execSQL("INSERT INTO proto_stage VALUES(?,?,?,?,?,?)", arrayOf<Any>(job, 1, "z", "late", 9, 0))
        }
        assertTrue("published stage rows remain immutable", postPublishInsert.isFailure)
        assertEquals(publishedRows, store.read())
        assertEquals(durableDigest, store.segmentDigest(job, 1))
    }

    @Test fun digestIsCheckedBeforeShortPublishCommit() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(Row(1, "a", "old", 60, false), Row(1, "b", "new", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        store.stage(job, 1, target, batchSize = 1)
        store.preparePublish(job)
        // Model file corruption that bypasses the normal immutability trigger. Digest protection
        // must reject publication before the bounded pointer-switch transaction starts.
        db.execSQL("DROP TRIGGER proto_stage_update_guard")
        db.execSQL("UPDATE proto_stage SET value=62 WHERE job=? AND sample='new'", arrayOf(job))
        val rejected = store.publish(job)
        assertFalse(rejected.published)
        assertEquals(old, store.read())
        assertEquals(0L, store.publishedVersion())
    }

    @Test fun changedCanonicalSourceRevisionInvalidatesPreparedStage() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(Row(1, "a", "new", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        store.stage(job, 1, target, batchSize = 1)
        store.advanceSourceRevision() // another source commit lands while this job is staged
        assertFalse(store.publish(job).published)
        assertEquals(old, store.read())
        assertEquals(0L, store.publishedVersion())
    }

    @Test fun invalidatedPreparedHeadsAreInvisibleAndVersionIdsAreNeverReusedForDisjointSegment() {
        val old = reference(listOf(Row(1, "base", "old-one", 10, false), Row(2, "base", "old-two", 20, false)))
        store.installBase(old)
        val staleRows = listOf(Row(1, "stale", "stale-one", 11, false))
        val stale = store.begin(Target(2, 0, 0), mapOf(1 to staleRows))
        store.stage(stale, 1, staleRows, batchSize = 1)
        assertTrue(store.preparePublish(stale, headBatchSize = 1).complete)
        assertEquals(1L, store.jobVersion(stale))

        // A's durable version-1 head exists when the source revision invalidates it. B is
        // disjoint and can now reserve a fresh version; readers must not join A's old head.
        store.advanceSourceRevision()
        val currentRows = listOf(Row(2, "current", "new-two", 21, false))
        val current = store.begin(Target(3, 0, 0), mapOf(2 to currentRows))
        store.stage(current, 2, currentRows, batchSize = 1)
        assertTrue(store.publish(current).published)
        assertEquals(2L, store.jobVersion(current))
        assertEquals(listOf(Row(1, "base", "old-one", 10, false), currentRows.single()), store.read())
        assertFalse(store.read().any { it.source == "stale" })
    }

    @Test fun invalidatedPreparedHeadsCannotConflictWithReplacementForOverlappingSegment() {
        val old = listOf(Row(1, "base", "same", 10, false))
        store.installBase(old)
        val staleRows = listOf(Row(1, "stale", "same", 11, false))
        val stale = store.begin(Target(2, 0, 0), mapOf(1 to staleRows))
        store.stage(stale, 1, staleRows, batchSize = 1)
        assertTrue(store.preparePublish(stale, headBatchSize = 1).complete)
        store.advanceSourceRevision()

        val currentRows = listOf(Row(1, "current", "same", 12, false))
        val current = store.begin(Target(3, 0, 0), mapOf(1 to currentRows))
        store.stage(current, 1, currentRows, batchSize = 1)
        assertTrue("replacement must publish despite stale same-segment head", store.publish(current).published)
        assertEquals(2L, store.jobVersion(current))
        assertEquals(currentRows, store.read())
    }

    @Test fun retentionInvalidationAfterPartialHeadPreparationDoesNotLeakStaleRowsOrReuseVersion() {
        val original = reference(listOf(
            Row(2, "base", "old-two", 20, false),
            Row(3, "base", "old-three", 30, false)
        ))
        store.installBase(original)
        val staleRows = listOf(
            Row(2, "stale", "stale-two", 21, false),
            Row(4, "stale", "stale-four", 41, false)
        )
        val stale = store.begin(Target(2, 0, 0), staleRows.groupBy { it.segment })
        staleRows.groupBy { it.segment }.forEach { (segment, rows) -> store.stage(stale, segment, rows, batchSize = 1) }
        val staleVersion = checkNotNull(store.reservePreparing(stale))
        assertEquals(1L, staleVersion)
        val beforeInvalidation = store.snapshot()
        val partiallyPrepared = store.preparePublish(stale, headBatchSize = 1) { batch ->
            if (batch == 1) store.advanceRetentionFloor(1)
        }
        assertFalse("invalidation must cancel the partially prepared publication", partiallyPrepared.complete)
        assertEquals("the durable stale head remains filtered by publication ownership", original, store.read())
        assertTrue("a reader snapshot spanning retention invalidation is rejected", runCatching { store.readAt(beforeInvalidation) }.isFailure)

        val currentRows = listOf(Row(3, "current", "current-three", 31, false))
        val current = store.begin(Target(2, store.restoreRevision(), store.retentionRevision()), mapOf(3 to currentRows))
        store.stage(current, 3, currentRows, batchSize = 1)
        assertTrue("a new disjoint publication progresses after partial stale preparation", store.publish(current).published)
        assertEquals("publication identity is never reused", 2L, store.jobVersion(current))
        assertEquals(listOf(original.single { it.segment == 2 }, currentRows.single()), store.read())
        assertFalse(store.read().any { it.source == "stale" })
    }

    @Test fun preparedHeadsFromBeforeRestoreStayInvisibleAfterRestartAndVersionIdsRemainMonotonic() {
        val original = listOf(Row(1, "base", "one", 1, false), Row(2, "base", "two", 2, false))
        store.installBase(original)
        val staleRows = listOf(Row(1, "stale", "one", 3, false), Row(2, "stale", "two", 4, false))
        val stale = store.begin(Target(2, 0, 0), staleRows.groupBy { it.segment })
        staleRows.groupBy { it.segment }.forEach { (segment, rows) -> store.stage(stale, segment, rows, batchSize = 1) }
        assertTrue(store.preparePublish(stale, headBatchSize = 1).complete)
        assertEquals(1L, store.jobVersion(stale))

        val restored = listOf(Row(1, "restored", "one-restored", 8, false), Row(2, "base", "two", 2, false))
        store.restore(restored)
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        assertEquals(restored, store.read())

        val replacementRows = listOf(Row(2, "current", "two-current", 9, false))
        val current = store.begin(Target(1, store.restoreRevision(), store.retentionRevision()), mapOf(2 to replacementRows))
        store.stage(current, 2, replacementRows, batchSize = 1)
        assertTrue("post-restore publication must ignore old-restore heads", store.publish(current).published)
        assertEquals(2L, store.jobVersion(current))
        assertEquals(listOf(restored.single { it.segment == 1 }, replacementRows.single()), store.read())
        assertFalse(store.read().any { it.source == "stale" })
    }

    @Test fun actualChildProcessDeathInsidePreparedHeadInsertRollsBackAndRetryPublishesOnce() {
        val old = listOf(Row(1, "base", "one", 1, false), Row(2, "base", "two", 2, false))
        val target = listOf(Row(1, "new", "one", 3, false), Row(2, "new", "two", 4, false))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), target.groupBy { it.segment })
        target.groupBy { it.segment }.forEach { (segment, rows) -> store.stage(job, segment, rows, batchSize = 1) }
        val version = checkNotNull(store.reservePreparing(job))
        db.execSQL("CREATE TABLE proto_stage_crash_target(job TEXT NOT NULL)")
        db.execSQL("INSERT INTO proto_stage_crash_target VALUES(?)", arrayOf(job))

        val signals = File(testRoot, "process_crash_signals")
        val token = UUID.randomUUID().toString().replace("-", "")
        val command = "am startservice -n de.pulselibre/.FitImportCrashTestService " +
            "--es ${FitImportCrashTestService.EXTRA_ROOT} ${shellArgument(testRoot.canonicalPath)} " +
            "--es ${FitImportCrashTestService.EXTRA_PHASE} ${FitImportCrashTestService.PHASE_STAGE_HEAD_PREPARE} " +
            "--es ${FitImportCrashTestService.EXTRA_RUN_TOKEN} $token " +
            "--es ${FitImportCrashTestService.EXTRA_STAGE_JOB} $job " +
            "--el ${FitImportCrashTestService.EXTRA_STAGE_VERSION} $version " +
            "--el ${FitImportCrashTestService.EXTRA_STAGE_RESTORE} ${store.restoreRevision()} " +
            "--ei ${FitImportCrashTestService.EXTRA_STAGE_SEGMENT} 1"
        val start = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        val output = android.os.ParcelFileDescriptor.AutoCloseInputStream(start).bufferedReader().use { it.readText() }
        assertTrue("emulator shell could not start the isolated stage crash child: $output", "Starting service" in output)
        val childPid = awaitStageChildStarted(signals, token)
        try {
            awaitStageHeadBarrier(signals, childPid, token)
            assertTrue("barrier must belong to a distinct service process", childPid > 0 && childPid != android.os.Process.myPid())
            assertTrue("child marker must identify this exact service process", ownsStageChild(childPid, token, signals))
            android.os.Process.killProcess(childPid)
            awaitStageChildExit(childPid, token, signals)
        } finally {
            if (ownsStageChild(childPid, token, signals)) {
                android.os.Process.killProcess(childPid)
                awaitStageChildExit(childPid, token, signals)
            }
        }

        // A new connection after SIGKILL sees the uncommitted head rolled back. The already
        // reserved job/version is durable, so retry prepares the same version and publishes once.
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        db.execSQL("DROP TRIGGER IF EXISTS proto_stage_head_crash_barrier")
        db.execSQL("DELETE FROM proto_stage_crash_target")
        assertEquals(0L, db.rawQuery("SELECT COUNT(*) FROM proto_heads WHERE job=?", arrayOf(job)).use { it.moveToFirst(); it.getLong(0) })
        assertEquals(old, store.read())
        assertTrue(store.preparePublish(job, headBatchSize = 1).complete)
        assertEquals(version, store.jobVersion(job))
        assertTrue(store.publish(job).published)
        assertEquals(target, store.read())
        assertEquals(1L, store.publishedVersion())
    }

    private fun awaitStageChildStarted(signals: File, token: String): Int {
        val started = File(signals, "started")
        val failure = File(signals, "failure")
        val deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(30)
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("stage crash child failed before start: ${failure.readText()}")
            if (started.isFile) {
                val parts = started.readText().trim().split('|')
                check(parts.size == 2 && parts[0] == token) { "started marker did not match test run" }
                val pid = parts[1].toIntOrNull() ?: error("invalid atomic child PID marker")
                check(pid > 0 && pid != android.os.Process.myPid() && ownsStageChild(pid, token, signals)) {
                    "started marker is not owned by this test's service process"
                }
                return pid
            }
            android.os.SystemClock.sleep(25)
        }
        error("stage crash child did not publish its PID marker")
    }

    private fun awaitStageHeadBarrier(signals: File, pid: Int, token: String) {
        val barrier = File(signals, "prototype_head_in_transaction")
        val failure = File(signals, "failure")
        val returned = File(signals, "prototype_head_insert_returned")
        val deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(60)
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (failure.isFile) error("stage crash child failed before SQLite barrier: ${failure.readText()}")
            if (barrier.isFile) {
                check(barrier.readText().startsWith("$token|")) { "stage SQLite barrier belongs to another test" }
                check(ownsStageChild(pid, token, signals)) { "stage child exited before SIGKILL" }
                return
            }
            if (returned.isFile) error("head INSERT returned without entering the SQLite trigger barrier")
            if (!ownsStageChild(pid, token, signals)) error("stage child exited before reaching in-transaction SQLite barrier")
            android.os.SystemClock.sleep(25)
        }
        error("stage child timed out before the actual SQLite INSERT barrier")
    }

    private fun awaitStageChildExit(pid: Int, token: String, signals: File) {
        val deadline = android.os.SystemClock.elapsedRealtime() + TimeUnit.SECONDS.toMillis(10)
        while (android.os.SystemClock.elapsedRealtime() < deadline && ownsStageChild(pid, token, signals)) android.os.SystemClock.sleep(25)
        assertFalse("owned SQLite crash-test child must exit after SIGKILL", ownsStageChild(pid, token, signals))
    }

    private fun ownsStageChild(pid: Int, token: String, signals: File): Boolean {
        if (pid <= 0 || !File("/proc/$pid/stat").let { it.exists() && runCatching { it.readText().split(' ').getOrNull(2) != "Z" }.getOrDefault(false) }) return false
        val marker = runCatching { File(signals, "started").readText().trim() }.getOrNull() ?: return false
        if (marker != "$token|$pid") return false
        val command = runCatching { File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).trimEnd('\u0000') }.getOrNull() ?: return false
        return command.startsWith("${context.packageName}:fitImportCrashTest")
    }

    private fun shellArgument(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_./-]+"))) { "Unsafe emulator test argument" }
        return value
    }

    @Test fun invalidationBetweenHeadBatchesStopsPreparationAndLeavesNoVisiblePartialVersion() {
        val old = listOf(Row(1, "base", "one", 1, false), Row(2, "base", "two", 2, false))
        store.installBase(old)
        val staleRows = listOf(Row(1, "stale", "one", 3, false), Row(2, "stale", "two", 4, false))
        val stale = store.begin(Target(2, 0, 0), mapOf(1 to staleRows.filter { it.segment == 1 }, 2 to staleRows.filter { it.segment == 2 }))
        staleRows.groupBy { it.segment }.forEach { (segment, rows) -> store.stage(stale, segment, rows, batchSize = 1) }
        val beforeRetention = store.snapshot()
        var batches = 0
        val prepared = store.preparePublish(stale, headBatchSize = 1) { count ->
            batches = count
            if (count == 1) store.advanceRetentionFloor(2)
        }
        assertFalse(prepared.complete)
        assertEquals(1, batches)
        assertTrue("retention must invalidate a multi-query reader snapshot", runCatching { store.readAt(beforeRetention) }.isFailure)
        assertFalse(store.publish(stale).published)
        assertTrue(store.read().none { it.segment < 2 && it.source != "live" })
    }

    @Test fun stagedRowsMatchExistingFullProjectionForOverlappingFitSources() {
        createFullProjectionFixture()
        val full = UnifiedMeasurements(db)
        full.ensureSchema()
        addFit("a", "g-a", "a-sample", 60.0, 1_000L)
        addFit("c", "g-c", "c-sample", 70.0, 86_401_000L)
        full.refresh()
        val old = activeProjectionRows()
        addFit("b", "g-b", "b-sample", 60.0, 1_000L)
        full.refresh()
        // Independently rebuild the full reference after the source change, rather than using only
        // the incremental result that the prototype is meant to replace eventually.
        db.execSQL("DELETE FROM unified_state WHERE key=?", arrayOf(ProjectionSignature.STATE_KEY))
        full.refresh()
        val target = activeProjectionRows()

        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 1)
        assertEquals(old, store.read())
        assertTrue(store.publish(job).published)
        assertEquals(target, store.read())
        assertFalse(target.single { it.source == "a" }.duplicate)
        assertTrue(target.single { it.source == "b" }.duplicate)
    }

    @Test fun syntheticFitDecoderGenerationReplacementMatchesFreshCanonicalProjection() {
        val canonicalRoot = Files.createTempDirectory(testRoot.toPath(), "canonical-fit-").toFile()
        val isolatedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = canonicalRoot
            override fun getDatabasePath(name: String): File = File(canonicalRoot, name)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, null)
            override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                              errorHandler: DatabaseErrorHandler?): SQLiteDatabase =
                SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)
        }
        val fixture = syntheticHeartRateFixture()
        val source = sha256(fixture)
        assertEquals("Android instrumentation fixture matches the pinned JVM fixture", EXPECTED_SYNTHETIC_FIT_SHA256, source)
        val original = File(canonicalRoot, "verified_fit/$source.fit").apply {
            parentFile?.mkdirs()
            writeBytes(fixture)
        }
        val initialDecode = requireNotNull(FitHistoricalObservations.decode(fixture))
        val initialCpu = android.os.Process.getElapsedCpuTime()
        val pssBeforeKb = Debug.getPss()
        var oldRows = emptyList<Row>()
        var targetRows = emptyList<Row>()
        var stageMetrics = StageMetrics(0, 0, 0)
        var publishMetrics = PublishMetrics(false, 0, 0, 0, 0)
        var liveWriterWaitUs = -1L
        var stagedRowCount = 0L
        var canonicalBeforeBytes = 0L
        var canonicalAfterBytes = 0L
        CirqaDatabase(isolatedContext).use { canonical ->
            canonical.ensureHistoricalStoreCopied()
            canonical.commitFitFile(
                sourceSha256 = source,
                fileBytes = fixture.size.toLong(),
                relativePath = "verified_fit/$source.fit",
                validatedAtEpochMillis = 1_790_000_000_000L,
                decoderVersion = "synthetic-stage-decoder-v1",
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                observations = initialDecode.observations,
                deviceMetadata = initialDecode.deviceMetadata,
                unmappedFields = emptyList(),
                deviceKey = "synthetic-fit-fixture",
                reviewCandidates = initialDecode.reviewCandidates,
                decodedFields = initialDecode.decodedFields
            )
            val canonicalFile = File(canonicalRoot, "cirqa_measurements.db")
            val full = UnifiedMeasurements(canonical.writableDatabase)
            full.ensureSchema()
            full.refresh()
            oldRows = activeRowsFromCanonical(canonical.writableDatabase)
            canonicalBeforeBytes = canonicalFile.length() + File(canonicalFile.path + "-wal").length()
            assertEquals("verified synthetic FIT fixture decodes to one active row", 1, oldRows.size)
            assertEquals(SYNTHETIC_FIT_PLACEHOLDER_HEART_RATE_BPM, oldRows.single().value)
            store.installBase(oldRows)

            // Model a decoder generation replacement through the canonical replay API. The
            // changed value is an isolated synthetic decoder output, never a device observation.
            val replacementObservations = initialDecode.observations.map { it.copy(value = 43.0) }
            val replacementGeneration = canonical.storeFitDecoderReplay(
                sourceSha256 = source,
                decoderVersion = "synthetic-stage-decoder-v2",
                profileVersion = FitHistoricalObservations.PROFILE_VERSION,
                replayedAtEpochMillis = 1_790_000_000_001L,
                observations = replacementObservations,
                deviceKey = "synthetic-fit-fixture",
                decodedFields = initialDecode.decodedFields
            )
            canonical.activateFitDecoderGeneration(source, replacementGeneration)
            full.refresh()
            canonicalAfterBytes = canonicalFile.length() + File(canonicalFile.path + "-wal").length()
            targetRows = activeRowsFromCanonical(canonical.writableDatabase)
            assertEquals("replacement activates one canonical row", 1, targetRows.size)
            assertEquals(43, targetRows.single().value)
            assertEquals(oldRows.single().source, targetRows.single().source)
            assertEquals(oldRows.single().sample, targetRows.single().sample)

            val affectedSegment = targetRows.single().segment
            val replacement = targetRows.filter { it.segment == affectedSegment }
            val job = store.begin(Target(2, 0, 0), mapOf(affectedSegment to replacement))
            var liveWaitNs = 0L
            stageMetrics = store.stage(job, affectedSegment, replacement, batchSize = 1) {
                if (it == 1) liveWaitNs = measureNanoTime { store.addLive("live-during-fit-replacement", 88) }
            }
            liveWriterWaitUs = TimeUnit.NANOSECONDS.toMicros(liveWaitNs)
            assertEquals("prepared replacement remains hidden", oldRows, store.read().filter { it.source != "live" })
            assertTrue("live row committed between bounded stage transactions", store.read().any { it.sample == "live-during-fit-replacement" })
            publishMetrics = store.publish(job)
            assertTrue(publishMetrics.published)
            stagedRowCount = store.rowsStaged(job)
            assertEquals("staged replacement equals a fresh full canonical projection", targetRows, store.read().filter { it.source != "live" })
            assertTrue("verified original remains byte-identical after replacement", original.isFile &&
                original.readBytes().contentEquals(fixture) && sha256(original.readBytes()) == source)
        }
        val stageBytes = file.length() + File(file.path + "-wal").length()
        android.util.Log.i("ProjectionStagePublish", "fixture=verified-synthetic-fit-generation-replacement original_bytes=${fixture.size} canonical_old_rows=${oldRows.size} canonical_replacement_rows=${targetRows.size} stage_rows=$stagedRowCount stage_txns=${stageMetrics.transactions} max_stage_txn_us=${stageMetrics.maxTransactionMicros} live_writer_wait_us=$liveWriterWaitUs final_publish_us=${publishMetrics.finalCommitMicros} pss_before_kb=$pssBeforeKb pss_after_kb=${Debug.getPss()} canonical_db_plus_wal_before_bytes=$canonicalBeforeBytes canonical_db_plus_wal_after_bytes=$canonicalAfterBytes stage_db_plus_wal_bytes=$stageBytes cpu_total_ms=${android.os.Process.getElapsedCpuTime() - initialCpu} equality_to_full_reference=true original_preserved=true")
    }

    @Test fun crashDuringStageResumesIdempotentlyAndCrashAfterPublishKeepsPublishedVersion() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(Row(1, "a", "old", 60, false), Row(1, "b", "new", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        try {
            store.stage(job, 1, target, batchSize = 1, failAfterTransactions = 1)
            throw AssertionError("injected stage crash did not occur")
        } catch (_: SimulatedCrash) { }
        assertEquals(old, store.read())
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        store.stage(job, 1, target, batchSize = 1)
        try {
            store.publish(job, crashAfterCommit = true)
            throw AssertionError("injected post-publish crash did not occur")
        } catch (_: SimulatedCrash) { }
        db.close()
        db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        store = Prototype(db)
        assertEquals(target, store.read())
        assertEquals(1L, store.publishedVersion())
        store.publish(job) // repeat is safe
        assertEquals(1L, store.publishedVersion())
    }

    @Test fun liveWritesRemainIndependentAndStaleRestoreOrRetentionTargetsCannotPublish() {
        val base = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "keep", 70, false)))
        store.installBase(base)
        val oldSnapshot = store.snapshot()
        val staged = reference(listOf(Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false)))
        val stale = store.begin(Target(2, 0, 0), mapOf(1 to staged.filter { it.segment == 1 }))
        store.stage(stale, 1, staged.filter { it.segment == 1 }, batchSize = 8)
        store.addLive("concurrent-live", 88)
        assertTrue(store.read().any { it.sample == "concurrent-live" })
        store.restore(base)
        assertTrue("restore must invalidate pinned logical reads", runCatching { store.readAt(oldSnapshot) }.isFailure)
        assertFalse(store.publish(stale).published)
        assertEquals(base, store.read().filter { it.source != "live" })

        val fresh = store.begin(Target(1, store.restoreRevision(), store.retentionRevision()), mapOf(1 to staged.filter { it.segment == 1 }))
        store.stage(fresh, 1, staged.filter { it.segment == 1 }, batchSize = 8)
        store.advanceRetentionFloor(2)
        assertFalse(store.publish(fresh).published)
        assertTrue(store.read().none { it.segment < 2 && it.source != "live" })
    }

    @Test fun readersAndLiveWriterRemainAvailableWhileStageWorkerIsPausedBetweenTransactions() {
        val old = reference(listOf(Row(1, "a", "old", 60, false)))
        val target = reference(listOf(
            Row(1, "a", "old", 60, false), Row(1, "b", "new-1", 61, false), Row(1, "b", "new-2", 62, false)
        ))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        val stageStarted = CountDownLatch(1)
        val allowStageToContinue = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val workerDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val liveDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val stageThread = Thread({
            try {
                Prototype(workerDb).stage(job, 1, target, batchSize = 1, afterTransaction = { count ->
                    if (count == 1) {
                        stageStarted.countDown()
                        check(allowStageToContinue.await(5, TimeUnit.SECONDS)) { "stage release timed out" }
                    }
                })
            } catch (problem: Throwable) {
                failure.set(problem)
            }
        }, "projection-prototype-stage")

        try {
            stageThread.start()
            assertTrue("first bounded stage transaction did not finish", stageStarted.await(5, TimeUnit.SECONDS))
            assertEquals(old, Prototype(liveDb).read().filter { it.source != "live" })
            Prototype(liveDb).addLive("during-stage", 77)
            assertTrue(Prototype(liveDb).read().any { it.sample == "during-stage" })
            assertEquals(old, Prototype(liveDb).read().filter { it.source != "live" })
        } finally {
            allowStageToContinue.countDown()
            stageThread.join(5_000L)
            workerDb.close()
            liveDb.close()
        }

        assertFalse("stage worker must finish after release", stageThread.isAlive)
        failure.get()?.let { throw AssertionError("stage worker failed", it) }
        assertEquals(old, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "during-stage" })
        assertTrue(store.publish(job).published)
        assertEquals(target, store.read().filter { it.source != "live" })
        assertTrue(store.read().any { it.sample == "during-stage" })
    }

    @Test fun readerTransactionCannotObserveMixedProjectionVersionsAcrossPublish() {
        val old = reference(listOf(Row(1, "a", "same", 60, false), Row(2, "c", "keep", 70, false)))
        val target = reference(listOf(Row(1, "a", "same", 60, false), Row(1, "b", "same", 60, false), Row(2, "c", "keep", 70, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target.filter { it.segment == 1 }))
        store.stage(job, 1, target.filter { it.segment == 1 }, batchSize = 10)

        val reader = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        assertTrue("reader connection must use WAL", reader.enableWriteAheadLogging())
        val snapshot = Prototype(reader).readCursor(Prototype(reader).snapshot())
        try {
            assertTrue(snapshot.moveToFirst()) // starts one statement-level WAL snapshot
            assertTrue(store.publish(job).published)
            val rowsFromPinnedStatement = buildList {
                add(rowFromCursor(snapshot))
                while (snapshot.moveToNext()) add(rowFromCursor(snapshot))
            }
            assertEquals(old, rowsFromPinnedStatement) // open SELECT still returns only the old published version
            assertEquals(target, Prototype(reader).read())
        } finally {
            snapshot.close()
            reader.close()
        }
    }

    @Test fun sealedRowsCannotBeChangedBeforePublication() {
        val old = reference(listOf(Row(1, "a", "original", 60, false)))
        val target = reference(listOf(Row(1, "a", "original", 60, false), Row(1, "b", "overlap", 61, false)))
        store.installBase(old)
        val job = store.begin(Target(2, 0, 0), mapOf(1 to target))
        store.stage(job, 1, target, batchSize = 10)
        val mutation = runCatching { db.execSQL("UPDATE proto_stage SET value=62 WHERE job=? AND sample='overlap'", arrayOf(job)) }
        assertTrue("seal trigger rejects edits", mutation.isFailure)
        assertTrue(store.publish(job).published)
        assertEquals(target, store.read())
    }

    @Test fun boundedSegmentPublishAndSingleStatementReaderStaySmall() {
        val base = (0 until 500).map { Row(it / 100, "s0", "r$it", it, false) }
            .sortedWith(compareBy<Row> { it.segment }.thenBy { it.source }.thenBy { it.sample })
        val target = base.map { if (it.segment == 2) it.copy(value = it.value + 1) else it }
        store.installBase(base)
        val job = store.begin(Target(2, 0, 0), mapOf(2 to target.filter { it.segment == 2 }))
        val stageMetrics = store.stage(job, 2, target.filter { it.segment == 2 }, batchSize = 25)
        assertEquals(25, stageMetrics.maxRowsPerTransaction)
        assertEquals(4, stageMetrics.transactions)
        var readMs = 0L
        repeat(5) { readMs += measureTimeMillis { assertEquals(base, store.read()) } }
        val memoryBeforeKb = Debug.getPss()
        val published = store.publish(job)
        val memoryAfterKb = Debug.getPss()
        assertTrue(published.published)
        assertEquals(target, store.read())
        assertTrue(readMs >= 0)
        assertTrue(file.length() > 0)
        assertEquals(100L, store.rowsStaged(job)) // only changed segment, not a second DB
        android.util.Log.i("ProjectionStagePublish", "fixture_rows=${base.size} stage_txns=${stageMetrics.transactions} stage_max_rows_per_txn=${stageMetrics.maxRowsPerTransaction} stage_max_txn_us=${stageMetrics.maxTransactionMicros} prepare_txns=${published.prepareTransactions} prepare_max_txn_us=${published.prepareMaxTransactionMicros} final_publish_us=${published.finalCommitMicros} five_reader_ms=$readMs pss_before_kb=$memoryBeforeKb pss_after_kb=$memoryAfterKb db_bytes=${file.length()} wal_bytes=${File(file.path + "-wal").length()} staged_rows=${store.rowsStaged(job)} published_heads=${published.headRows}")
    }

    @Test fun benchmarkScaleFixtureKeepsWritesBoundedAndLiveWaitSmall() {
        val overallStart = System.nanoTime()
        val overallCpuStartMs = android.os.Process.getElapsedCpuTime()
        val pssBeforeKb = Debug.getPss()
        val days = InstrumentationRegistry.getArguments().getString("projectionStageDays")?.toIntOrNull() ?: 37
        require(days == 37 || days == 365) { "projectionStageDays must be 37 or 365" }
        if (days == 365) {
            val memory = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
            val minimumDbAndReserveBytes = 2_000_000_000L
            val minimumAvailableMemoryBytes = 1_000_000_000L
            if (testRoot.usableSpace < minimumDbAndReserveBytes || memory.availMem < minimumAvailableMemoryBytes) {
                android.util.Log.i("ProjectionStagePublish", "status=BLOCKED reason=365d_fixture_resource_budget " +
                    "usable_bytes=${testRoot.usableSpace} required_disk_bytes=$minimumDbAndReserveBytes " +
                    "available_memory_bytes=${memory.availMem} required_memory_bytes=$minimumAvailableMemoryBytes")
                org.junit.Assume.assumeTrue("365-day Stage/Publish fixture exceeds the isolated emulator resource reserve", false)
            }
        }
        val minutes = days * 1_440
        val base = ArrayList<Row>(minutes + minutes / 2 + minutes / 3 + minutes / 15)
        for (minute in 0 until minutes) {
            val segment = minute / 1_440 + 1
            base += Row(segment, "fit", "heart_rate-$minute", 50 + ((minute + 1) * 7) % 60, false)
            if (minute % 2 == 0) base += Row(segment, "fit", "respiration-$minute", 10 + (minute + 1) % 8, false)
            if (minute % 3 == 0) base += Row(segment, "fit", "stress-$minute", ((minute + 1) * 13) % 100, false)
            if (minute % 15 == 0) base += Row(segment, "fit", "spo2-$minute", 90 + (minute + 1) % 10, false)
        }
        val expectedRows = minutes + (minutes + 1) / 2 + (minutes + 2) / 3 + (minutes + 14) / 15
        assertEquals(expectedRows, base.size) // same 365-day row shape as HistoryReadBenchmarkTest
        val totalRows = base.size
        var targetBySegment = base.map { it.copy(value = it.value + 1) }.groupBy { it.segment }
        val changedSegments = targetBySegment.size
        store.installBase(base)
        base.clear()
        val baseDbBytes = file.length() + File(file.path + "-wal").length()
        if (days == 365 && baseDbBytes > 1_500_000_000L) {
            android.util.Log.i("ProjectionStagePublish", "status=BLOCKED reason=365d_fixture_database_budget " +
                "base_db_wal_bytes=$baseDbBytes max_database_bytes=1500000000")
            org.junit.Assume.assumeTrue("365-day Stage/Publish fixture exceeds its database byte budget", false)
        }
        val job = store.begin(Target(2, 0, 0), targetBySegment)
        val stageStarted = CountDownLatch(1)
        val continueStage = CountDownLatch(1)
        val stageFailure = AtomicReference<Throwable?>(null)
        val stageMetrics = AtomicReference<List<StageMetrics>>(emptyList())
        val liveDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val stageDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val stageThread = Thread({
            try {
                val metrics = ArrayList<StageMetrics>()
                targetBySegment.toSortedMap().entries.forEachIndexed { index, entry ->
                    val segment = entry.key
                    val rows = entry.value
                    metrics += Prototype(stageDb).stage(job, segment, rows, batchSize = 256, afterTransaction = { count ->
                        if (index == 0 && count == 1) {
                            stageStarted.countDown()
                            check(continueStage.await(10, TimeUnit.SECONDS)) { "benchmark stage release timed out" }
                        }
                    })
                }
                stageMetrics.set(metrics)
            } catch (failure: Throwable) {
                stageFailure.set(failure)
            }
        }, "projection-prototype-${days}d-stage")
        var liveWaitMicros = -1L
        var warmReadMs = 0L
        var publishMetrics = PublishMetrics(false, 0, 0, 0, 0)
        var postStageDbBytes = 0L
        var postPublishBytes = 0L
        var stageElapsedMs = 0L
        try {
            val stageWallStart = System.nanoTime()
            stageThread.start()
            assertTrue("stage did not reach a gap between bounded transactions", stageStarted.await(10, TimeUnit.SECONDS))
            liveWaitMicros = TimeUnit.NANOSECONDS.toMicros(measureNanoTime {
                Prototype(liveDb).addLive("benchmark-live", 72)
            })
            continueStage.countDown()
            stageThread.join(120_000L)
            stageElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stageWallStart)
            assertFalse("$days-day stage worker timed out", stageThread.isAlive)
            stageFailure.get()?.let { throw AssertionError("$days-day stage failed", it) }
            postStageDbBytes = file.length() + File(file.path + "-wal").length()
            if (days == 365 && (postStageDbBytes > 1_500_000_000L || testRoot.usableSpace < 512_000_000L)) {
                android.util.Log.i("ProjectionStagePublish", "status=BLOCKED reason=365d_fixture_stage_budget " +
                    "staged_db_wal_bytes=$postStageDbBytes max_database_bytes=1500000000 usable_bytes=${testRoot.usableSpace} " +
                    "required_free_bytes=512000000")
                org.junit.Assume.assumeTrue("365-day Stage/Publish fixture exceeded its storage reserve", false)
            }
            val visibleSnapshot = store.snapshot()
            var readNanos = 0L
            repeat(5) {
                readNanos += measureNanoTime {
                    assertEquals(totalRows.toLong() + 1L, store.countAt(visibleSnapshot))
                    assertEquals(days + 1, store.countsBySegmentAt(visibleSnapshot).size)
                }
            }
            warmReadMs = TimeUnit.NANOSECONDS.toMillis(readNanos)
            publishMetrics = store.publish(job)
            postPublishBytes = file.length() + File(file.path + "-wal").length()
            assertTrue(publishMetrics.published)
            val publishedSnapshot = store.snapshot()
            assertEquals(totalRows.toLong() + 1L, store.countAt(publishedSnapshot))
            assertEquals(days + 1, store.countsBySegmentAt(publishedSnapshot).size)
            assertTrue(stageMetrics.get().all { it.maxRowsPerTransaction <= 256 })
            assertEquals(days, publishMetrics.headRows)
            assertTrue("final publication transaction only switches a fixed number of rows", publishMetrics.finalCommitMicros < 100_000)
        } finally {
            continueStage.countDown()
            stageThread.join(5_000L)
            stageDb.close()
            liveDb.close()
        }
        val allStage = stageMetrics.get()
        val maxStageMicros = allStage.maxOfOrNull { it.maxTransactionMicros } ?: 0L
        val stageTransactions = allStage.sumOf { it.transactions }
        val pssAfterKb = Debug.getPss()
        val totalMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - overallStart)
        android.util.Log.i("ProjectionStagePublish", "fixture=benchmark-${days}d rows=$totalRows changed_segments=$changedSegments stage_txns=$stageTransactions stage_max_txn_us=$maxStageMicros head_prepare_txns=${publishMetrics.prepareTransactions} head_prepare_max_txn_us=${publishMetrics.prepareMaxTransactionMicros} final_publish_us=${publishMetrics.finalCommitMicros} live_writer_wait_us=$liveWaitMicros stage_total_ms=$stageElapsedMs five_warm_count_summary_ms=$warmReadMs pss_before_kb=$pssBeforeKb pss_after_kb=$pssAfterKb base_db_wal_bytes=$baseDbBytes staged_db_wal_bytes=$postStageDbBytes published_db_wal_bytes=$postPublishBytes final_db_bytes=${file.length()} final_wal_bytes=${File(file.path + "-wal").length()} staged_rows=${store.rowsStaged(job)} published_heads=${publishMetrics.headRows} total_ms=$totalMs cpu_total_ms=${android.os.Process.getElapsedCpuTime() - overallCpuStartMs}")

        // Production-shaped single-source update: only one day/segment is staged even though the
        // published fixture contains many days. This is intentionally a bounded test prototype,
        // not an activated production schema or an assertion that FIT files always map to one day.
        val oneFitSegment = days / 2 + 1
        val replacement = targetBySegment.getValue(oneFitSegment).map { it.copy(value = it.value + 1) }
        // Release the scale fixture's million-row in-memory staging map before checking the one-source
        // replacement. Equality is verified with streaming SQLite cursors against the prior published
        // projection, substituting only this segment's expected rows; this keeps the check bounded.
        targetBySegment = emptyMap()
        val oneFitPssBeforeKb = Debug.getPss()
        val oneFitCpuBeforeMs = android.os.Process.getElapsedCpuTime()
        val oneFitDbBeforeBytes = file.length()
        val oneFitWalBeforeBytes = File(file.path + "-wal").length()
        val oneFitBeforeBytes = file.length() + File(file.path + "-wal").length()
        val oneFitJob = store.begin(Target(3, 0, 0), mapOf(oneFitSegment to replacement))
        val oneFitStageStarted = CountDownLatch(1)
        val oneFitContinue = CountDownLatch(1)
        val oneFitMetrics = AtomicReference<StageMetrics?>(null)
        val oneFitFailure = AtomicReference<Throwable?>(null)
        val oneFitDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        val oneFitLiveDb = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE)
        var oneFitLiveWaitUs = -1L
        val oneFitWorker = Thread({
            try {
                oneFitMetrics.set(Prototype(oneFitDb).stage(oneFitJob, oneFitSegment, replacement, batchSize = 256, afterTransaction = { count ->
                    if (count == 1) {
                        oneFitStageStarted.countDown()
                        check(oneFitContinue.await(10, TimeUnit.SECONDS)) { "single-FIT stage release timed out" }
                    }
                }))
            } catch (problem: Throwable) { oneFitFailure.set(problem) }
        }, "projection-prototype-one-fit-stage")
        val oneFitStarted = System.nanoTime()
        try {
            oneFitWorker.start()
            assertTrue("single-FIT stage did not reach a bounded transaction boundary", oneFitStageStarted.await(10, TimeUnit.SECONDS))
            oneFitLiveWaitUs = TimeUnit.NANOSECONDS.toMicros(measureNanoTime {
                Prototype(oneFitLiveDb).addLive("benchmark-one-fit-live", 73)
            })
            oneFitContinue.countDown()
            oneFitWorker.join(120_000L)
            assertFalse("single-FIT stage worker timed out", oneFitWorker.isAlive)
            oneFitFailure.get()?.let { throw AssertionError("single-FIT stage failed", it) }
        } finally {
            oneFitContinue.countDown()
            oneFitWorker.join(5_000L)
            oneFitDb.close()
            oneFitLiveDb.close()
        }
        val oneFitStage = checkNotNull(oneFitMetrics.get())
        val oneFitStageMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oneFitStarted)
        val oneFitStagedBytes = file.length() + File(file.path + "-wal").length()
        val oneFitDbStagedBytes = file.length()
        val oneFitWalStagedBytes = File(file.path + "-wal").length()
        val oneFitExpectedSnapshot = store.snapshot()
        val previousHeadOwners = store.publishedHeadOwnersAt(oneFitExpectedSnapshot)
        val oneFitReadSnapshot = store.snapshot()
        var oneFitReadNanos = 0L
        repeat(5) {
            oneFitReadNanos += measureNanoTime {
                assertEquals("single-FIT stage leaked before publication", totalRows.toLong() + 2L, store.countAt(oneFitReadSnapshot))
            }
        }
        val oneFitPublish = store.publish(oneFitJob)
        assertTrue("single-FIT replacement did not publish", oneFitPublish.published)
        val oneFitActualSnapshot = store.snapshot()
        if (days >= 365) {
            // Avoid allocating a million Row objects for the 365-day case. A published logical
            // view is the immutable base plus one sealed stage per selected head, so prove full-view
            // equality by checking that only the target owner changed and its exact stage rows equal
            // the replacement. Smaller fixtures retain row-by-row full-view comparison.
            val expectedHeadOwners = previousHeadOwners + (
                oneFitSegment to PublicationOwner(checkNotNull(store.jobVersion(oneFitJob)), oneFitJob)
            )
            assertEquals("only the replaced segment may change its immutable published owner",
                expectedHeadOwners, store.publishedHeadOwnersAt(oneFitActualSnapshot))
            assertEquals("replacement segment must exactly match its verified staged projection",
                replacement.sortedWith(compareBy<Row> { it.source }.thenBy { it.sample }),
                store.rowsForJob(oneFitJob, oneFitSegment))
        } else {
            val expectedCursor = store.readCursor(oneFitExpectedSnapshot)
            val actualCursor = store.readCursor(oneFitActualSnapshot)
            fun nextNonLive(cursor: android.database.Cursor): Row? {
                while (cursor.moveToNext()) {
                    val row = rowFromCursor(cursor)
                    if (row.source != "live") return row
                }
                return null
            }
            var expectedRow = nextNonLive(expectedCursor)
            var actualRow = nextNonLive(actualCursor)
            val replacementBySample = replacement.sortedBy { it.sample }
            var replacementIndex = 0
            while (expectedRow != null) {
                if (expectedRow.segment == oneFitSegment) {
                    while (expectedRow?.segment == oneFitSegment) expectedRow = nextNonLive(expectedCursor)
                    while (actualRow?.segment == oneFitSegment) {
                        assertTrue("single-FIT replacement has extra rows", replacementIndex < replacementBySample.size)
                        assertEquals("single-FIT replacement row differs from expected projection",
                            replacementBySample[replacementIndex++], actualRow)
                        actualRow = nextNonLive(actualCursor)
                    }
                    assertEquals("single-FIT replacement has missing rows", replacementBySample.size, replacementIndex)
                } else {
                    assertEquals("unchanged segment differs from prior published projection", expectedRow, actualRow)
                    expectedRow = nextNonLive(expectedCursor)
                    actualRow = nextNonLive(actualCursor)
                }
            }
            assertEquals("published projection has extra non-live rows", null, actualRow)
            expectedCursor.close()
            actualCursor.close()
        }
        assertEquals("live samples and all historical rows remain visible after replacement",
            totalRows.toLong() + 2L, store.countAt(oneFitActualSnapshot))
        val oneFitPublishedBytes = file.length() + File(file.path + "-wal").length()
        val oneFitPssAfterKb = Debug.getPss()
        android.util.Log.i("ProjectionStagePublish", "fixture=benchmark-${days}d-one-fit total_rows=$totalRows affected_segment=$oneFitSegment replaced_rows=${replacement.size} staged_rows=${store.rowsStaged(oneFitJob)} stage_txns=${oneFitStage.transactions} stage_max_txn_us=${oneFitStage.maxTransactionMicros} prepare_txns=${oneFitPublish.prepareTransactions} prepare_max_txn_us=${oneFitPublish.prepareMaxTransactionMicros} final_publish_us=${oneFitPublish.finalCommitMicros} live_writer_wait_us=$oneFitLiveWaitUs stage_total_ms=$oneFitStageMs five_warm_count_summary_ms=${TimeUnit.NANOSECONDS.toMillis(oneFitReadNanos)} pss_before_kb=$oneFitPssBeforeKb pss_after_kb=$oneFitPssAfterKb db_before_bytes=$oneFitDbBeforeBytes wal_before_bytes=$oneFitWalBeforeBytes db_staged_bytes=$oneFitDbStagedBytes wal_staged_bytes=$oneFitWalStagedBytes db_published_bytes=${file.length()} wal_published_bytes=${File(file.path + "-wal").length()} stage_plus_wal_before_bytes=$oneFitBeforeBytes stage_plus_wal_after_bytes=$oneFitStagedBytes publish_plus_wal_after_bytes=$oneFitPublishedBytes cpu_total_ms=${android.os.Process.getElapsedCpuTime() - oneFitCpuBeforeMs} equality_to_expected_projection=true")
    }

    private fun reference(rows: List<Row>): List<Row> = rows
        .groupBy { Triple(it.segment, it.sample, it.value) }
        .flatMap { (_, copies) -> copies.sortedBy { it.source }.mapIndexed { index, row -> row.copy(duplicate = index > 0) } }
        .sortedWith(compareBy<Row> { it.segment }.thenBy { it.source }.thenBy { it.sample })

    private fun rowFromCursor(c: android.database.Cursor) = Row(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4) != 0)

    private fun digest(rows: List<Row>): String {
        val canonical = rows.sortedWith(compareBy<Row> { it.source }.thenBy { it.sample }).joinToString("\n") {
            "${it.source}\u0000${it.sample}\u0000${it.value}\u0000${if (it.duplicate) 1 else 0}"
        }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun createFullProjectionFixture() {
        db.execSQL("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,kind TEXT NOT NULL,payload_json TEXT NOT NULL)")
        db.execSQL("CREATE TABLE observations(device_id TEXT NOT NULL,metric TEXT NOT NULL,measured_at_ms INTEGER NOT NULL,value REAL NOT NULL,unit TEXT NOT NULL,sample_id TEXT NOT NULL DEFAULT '',received_at_ms INTEGER,PRIMARY KEY(device_id,metric,measured_at_ms,sample_id))")
        db.execSQL("CREATE TABLE fit_observation_provenance(sample_id TEXT PRIMARY KEY NOT NULL,source_sha256 TEXT NOT NULL)")
        db.execSQL("CREATE TABLE fit_generation_observations(generation_id TEXT NOT NULL,sample_id TEXT NOT NULL,device_id TEXT NOT NULL,metric TEXT NOT NULL,measured_at_ms INTEGER NOT NULL,value REAL NOT NULL,unit TEXT NOT NULL,received_at_ms INTEGER,global_message_number INTEGER NOT NULL DEFAULT 55,timestamp_origin TEXT NOT NULL DEFAULT 'DIRECT',PRIMARY KEY(generation_id,sample_id))")
        db.execSQL("CREATE TABLE fit_active_generations(source_sha256 TEXT PRIMARY KEY NOT NULL,generation_id TEXT NOT NULL UNIQUE)")
        db.execSQL("CREATE TABLE fit_decoder_generations(generation_id TEXT PRIMARY KEY NOT NULL,output_count INTEGER NOT NULL,source_sha256 TEXT NOT NULL)")
    }

    private fun addFit(source: String, generation: String, sample: String, value: Double, atMs: Long) {
        db.execSQL("INSERT INTO fit_decoder_generations VALUES(?,?,?)", arrayOf<Any>(generation, 1, source))
        db.execSQL("INSERT INTO fit_active_generations VALUES(?,?)", arrayOf(source, generation))
        db.execSQL("INSERT INTO fit_observation_provenance VALUES(?,?)", arrayOf(sample, source))
        db.execSQL("INSERT INTO fit_generation_observations(generation_id,sample_id,device_id,metric,measured_at_ms,value,unit,global_message_number,timestamp_origin) VALUES(?,?,'fit','heart_rate',?,?,'bpm',55,'DIRECT')", arrayOf<Any>(generation, sample, atMs, value))
    }

    private fun activeProjectionRows(): List<Row> = db.rawQuery(
        """SELECT u.measured_at_ms,p.source_sha256,u.sample_id,CAST(u.value AS INTEGER),u.display_duplicate
           FROM unified_measurements u JOIN fit_observation_provenance p ON p.sample_id=u.sample_id
           WHERE u.origin='band' ORDER BY u.measured_at_ms,p.source_sha256,u.sample_id""", null
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(Row(((cursor.getLong(0) / 86_400_000L) + 1).toInt(), cursor.getString(1), cursor.getString(2), cursor.getInt(3), cursor.getInt(4) != 0))
    } }

    private fun activeRowsFromCanonical(database: SQLiteDatabase): List<Row> = database.rawQuery(
        """SELECT u.measured_at_ms,p.source_sha256,u.sample_id,CAST(u.value AS INTEGER),u.display_duplicate
           FROM unified_measurements u JOIN fit_observation_provenance p ON p.sample_id=u.sample_id
           WHERE u.origin='band' ORDER BY u.measured_at_ms,p.source_sha256,u.sample_id""", null
    ).use { cursor -> buildList {
        while (cursor.moveToNext()) add(Row(((cursor.getLong(0) / 86_400_000L) + 1).toInt(),
            cursor.getString(1), cursor.getString(2), cursor.getInt(3), cursor.getInt(4) != 0))
    } }

    /** Same fully synthetic byte sequence as SyntheticFitFixtures.heartRatePlaceholder in the JVM source set. */
    private fun syntheticHeartRateFixture(): ByteArray {
        val payload = byteArrayOf(
            0x40, 0x00, 0x00, 20, 0x00, 0x02,
            0xfd.toByte(), 0x04, 0x86.toByte(), 0x03, 0x01, 0x02, 0x00,
            0x10, 0x27, 0x00, 0x10, SYNTHETIC_FIT_PLACEHOLDER_HEART_RATE_BPM.toByte()
        )
        val file = ByteArray(14 + payload.size + 2)
        file[0] = 14
        file[1] = 0x20
        file[2] = 100
        file[3] = 0
        file[4] = payload.size.toByte()
        file[5] = (payload.size ushr 8).toByte()
        file[6] = 0
        file[7] = 0
        ".FIT".toByteArray(Charsets.US_ASCII).copyInto(file, 8)
        val headerCrc = FitFileHeader.crc16(file, 0, 12)
        file[12] = headerCrc.toByte()
        file[13] = (headerCrc ushr 8).toByte()
        payload.copyInto(file, 14)
        val fileCrc = FitFileHeader.crc16(file, 0, file.size - 2)
        file[file.lastIndex - 1] = fileCrc.toByte()
        file[file.lastIndex] = (fileCrc ushr 8).toByte()
        return file
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    private companion object {
        const val SYNTHETIC_FIT_PLACEHOLDER_HEART_RATE_BPM = 42
        const val EXPECTED_SYNTHETIC_FIT_SHA256 = "9c6f9a7c2ecfa337cf99faf224df82c117300d06ece28f79af0cc63c1c813c8e"
    }

    private class SimulatedCrash : RuntimeException()
    private data class StageMetrics(val transactions: Int, val maxRowsPerTransaction: Int, val maxTransactionMicros: Long)
    private data class PublicationOwner(val version: Long, val job: String)
    private data class PublishMetrics(
        val published: Boolean,
        val prepareTransactions: Int,
        val prepareMaxTransactionMicros: Long,
        val finalCommitMicros: Long,
        val headRows: Int
    )
    private data class PreparationMetrics(val complete: Boolean, val transactions: Int, val maxTransactionMicros: Long)
    private data class Segment(val segment: Int, val count: Long, val digest: String, val state: String)
    private data class JobState(val state: String, val targetSource: Long, val targetRestore: Long,
                                val targetRetention: Long, val version: Long?, val expectedSegments: Int, val preparedSegments: Int)
    private data class ManifestState(val published: Long, val nextVersion: Long, val sourceRevision: Long, val publishedSourceRevision: Long, val restoreRevision: Long,
                                     val retentionRevision: Long, val retentionFloor: Int,
                                     val pendingJob: String?, val pendingVersion: Long?)

    private inner class Prototype(private val database: SQLiteDatabase) {
        fun createSchema() {
            database.execSQL("CREATE TABLE proto_manifest(id INTEGER PRIMARY KEY CHECK(id=1), published INTEGER NOT NULL, next_version INTEGER NOT NULL, source_rev INTEGER NOT NULL, published_source_rev INTEGER NOT NULL, restore_rev INTEGER NOT NULL, retention_rev INTEGER NOT NULL, retention_floor INTEGER NOT NULL, pending_job TEXT, pending_version INTEGER)")
            database.execSQL("INSERT INTO proto_manifest VALUES(1,0,1,0,0,0,0,0,NULL,NULL)")
            database.execSQL("CREATE TABLE proto_jobs(id TEXT PRIMARY KEY, target_source INTEGER NOT NULL, target_restore INTEGER NOT NULL, target_retention INTEGER NOT NULL, state TEXT NOT NULL, version INTEGER, expected_segments INTEGER NOT NULL, prepared_segments INTEGER NOT NULL DEFAULT 0)")
            database.execSQL("CREATE TABLE proto_job_segments(job TEXT NOT NULL, segment INTEGER NOT NULL, expected_count INTEGER NOT NULL, expected_digest TEXT NOT NULL, state TEXT NOT NULL, PRIMARY KEY(job,segment)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_base(segment INTEGER NOT NULL, source TEXT NOT NULL, sample TEXT NOT NULL, value INTEGER NOT NULL, duplicate INTEGER NOT NULL, PRIMARY KEY(segment,source,sample)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_stage(job TEXT NOT NULL, segment INTEGER NOT NULL, source TEXT NOT NULL, sample TEXT NOT NULL, value INTEGER NOT NULL, duplicate INTEGER NOT NULL, PRIMARY KEY(job,segment,source,sample)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_heads(restore_rev INTEGER NOT NULL, segment INTEGER NOT NULL, version INTEGER NOT NULL, job TEXT NOT NULL, PRIMARY KEY(restore_rev,segment,version)) WITHOUT ROWID")
            database.execSQL("CREATE TABLE proto_live(sample TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            database.execSQL("""CREATE TRIGGER proto_stage_insert_guard BEFORE INSERT ON proto_stage
                WHEN COALESCE((SELECT state FROM proto_job_segments WHERE job=NEW.job AND segment=NEW.segment), '') <> 'STAGING'
                BEGIN SELECT RAISE(ABORT, 'stage segment is sealed'); END""")
            database.execSQL("""CREATE TRIGGER proto_stage_update_guard BEFORE UPDATE ON proto_stage
                WHEN COALESCE((SELECT state FROM proto_job_segments WHERE job=OLD.job AND segment=OLD.segment), '') <> 'STAGING'
                BEGIN SELECT RAISE(ABORT, 'stage segment is sealed'); END""")
            database.execSQL("""CREATE TRIGGER proto_stage_delete_guard BEFORE DELETE ON proto_stage
                WHEN COALESCE((SELECT state FROM proto_job_segments WHERE job=OLD.job AND segment=OLD.segment), '') <> 'STAGING'
                BEGIN SELECT RAISE(ABORT, 'stage segment is sealed'); END""")
            database.execSQL("""CREATE TRIGGER proto_head_insert_guard BEFORE INSERT ON proto_heads
                WHEN NOT EXISTS (SELECT 1 FROM proto_manifest WHERE id=1 AND pending_job=NEW.job AND pending_version=NEW.version AND restore_rev=NEW.restore_rev)
                  OR COALESCE((SELECT state FROM proto_jobs WHERE id=NEW.job), '') <> 'PREPARING'
                BEGIN SELECT RAISE(ABORT, 'publication head is not reserved'); END""")
            database.execSQL("CREATE TRIGGER proto_head_update_guard BEFORE UPDATE ON proto_heads BEGIN SELECT RAISE(ABORT, 'published head is immutable'); END")
            database.execSQL("CREATE TRIGGER proto_head_delete_guard BEFORE DELETE ON proto_heads BEGIN SELECT RAISE(ABORT, 'published head is immutable'); END")
        }

        fun installBase(rows: List<Row>) { write { database.execSQL("DELETE FROM proto_base"); rows.forEach { insertBase(it) }; database.execSQL("UPDATE proto_manifest SET source_rev=1,published_source_rev=1 WHERE id=1") } }
        fun begin(target: Target, expectedSegments: Map<Int, List<Row>>): String {
            val id = UUID.randomUUID().toString()
            write {
                val manifest = manifestState()
                check(target.sourceRevision == manifest.sourceRevision || target.sourceRevision == manifest.sourceRevision + 1) {
                    "target source revision is not the next canonical revision"
                }
                if (target.sourceRevision == manifest.sourceRevision + 1) {
                    check(target.sourceRevision > manifest.publishedSourceRevision) { "target source revision is already published" }
                    database.execSQL("UPDATE proto_manifest SET source_rev=? WHERE id=1", arrayOf(target.sourceRevision))
                }
                database.execSQL("INSERT INTO proto_jobs VALUES(?,?,?,?,'STAGING',NULL,?,0)", arrayOf<Any>(id, target.sourceRevision, target.restoreRevision, target.retentionRevision, expectedSegments.size))
                expectedSegments.forEach { (segment, rows) ->
                    database.execSQL("INSERT INTO proto_job_segments VALUES(?,?,?,?,'STAGING')", arrayOf<Any>(id, segment, rows.size, digest(rows)))
                }
            }
            return id
        }

        fun stage(
            job: String,
            segment: Int,
            rows: List<Row>,
            batchSize: Int,
            failAfterTransactions: Int = Int.MAX_VALUE,
            afterTransaction: ((count: Int) -> Unit)? = null,
        ): StageMetrics {
            require(batchSize > 0)
            require(rows.all { it.segment == segment })
            val expected = database.rawQuery("SELECT expected_count,expected_digest,state FROM proto_job_segments WHERE job=? AND segment=?", arrayOf(job, segment.toString())).use { c ->
                check(c.moveToFirst()) { "stage segment not found" }
                Triple(c.getLong(0), c.getString(1), c.getString(2))
            }
            check(rows.size.toLong() == expected.first && digest(rows) == expected.second) { "retry target differs from durable segment manifest" }
            if (expected.third == "READY" || expected.third == "PUBLISHED") {
                check(segmentMatches(job, segment, expected.first, expected.second)) { "sealed segment integrity failure" }
                return StageMetrics(0, 0, 0)
            }
            check(expected.third == "STAGING" || expected.third == "SEALING") { "segment is ${expected.third}, cannot stage" }
            var txns = 0; var maxRows = 0; var maxMs = 0L
            if (expected.third == "STAGING") rows.chunked(batchSize).forEach { chunk ->
                val elapsed = measureNanoTime {
                    write {
                        check(segmentState(job, segment) == "STAGING") { "segment sealed while staging" }
                        chunk.forEach { row ->
                            database.execSQL("INSERT OR IGNORE INTO proto_stage VALUES(?,?,?,?,?,?)", arrayOf<Any>(job, segment, row.source, row.sample, row.value, if (row.duplicate) 1 else 0))
                            check(stagedRowEquals(job, segment, row)) { "idempotent stage retry found a different durable row" }
                        }
                    }
                }
                txns++; maxRows = maxOf(maxRows, chunk.size); maxMs = maxOf(maxMs, nanosToMicros(elapsed))
                if (txns == failAfterTransactions) throw SimulatedCrash()
                afterTransaction?.invoke(txns)
            }
            write {
                database.execSQL("UPDATE proto_job_segments SET state='SEALING' WHERE job=? AND segment=? AND state='STAGING'", arrayOf<Any>(job, segment))
            }
            check(segmentState(job, segment) == "SEALING" || segmentState(job, segment) == "READY")
            // Once SEALING is committed, trigger guards reject all further row changes. The full
            // digest scan is outside a write transaction and can be safely resumed after a crash.
            check(segmentMatches(job, segment, expected.first, expected.second)) {
                "staged segment count/digest differs from its durable target"
            }
            write {
                database.execSQL("UPDATE proto_job_segments SET state='READY' WHERE job=? AND segment=? AND state='SEALING'", arrayOf<Any>(job, segment))
                database.execSQL("UPDATE proto_jobs SET state='READY' WHERE id=? AND state='STAGING' AND NOT EXISTS (SELECT 1 FROM proto_job_segments WHERE job=? AND state<>'READY')", arrayOf(job, job))
            }
            return StageMetrics(txns, maxRows, maxMs)
        }

        fun preparePublish(job: String, headBatchSize: Int = 64, afterHeadBatch: ((Int) -> Unit)? = null): PreparationMetrics {
            require(headBatchSize > 0)
            val segments = segmentManifest(job)
            if (segments.isEmpty() || segments.any { it.state != "READY" && it.state != "PUBLISHED" }) return PreparationMetrics(false, 0, 0)
            // Stage rows are sealed and immutable. Verify all bytes before acquiring the final
            // publication slot, keeping the expensive scan outside SQLite write transactions.
            if (segments.any { !segmentMatches(job, it.segment, it.count, it.digest) }) return PreparationMetrics(false, 0, 0)
            val reserveMs = nanosToMicros(measureNanoTime { reservePreparing(job) })
            val state = jobState(job) ?: return PreparationMetrics(false, 0, reserveMs)
            if (state.state == "PREPARED") return PreparationMetrics(true, 1, reserveMs)
            if (state.state != "PREPARING") return PreparationMetrics(false, 0, reserveMs)
            val version = state.version ?: return PreparationMetrics(false, 0, reserveMs)
            var transactions = 1
            var maxMs = reserveMs
            var completedBatches = 0
            for (chunk in segments.map { it.segment }.chunked(headBatchSize)) {
                val beforeBatch = jobState(job)
                if (beforeBatch?.state != "PREPARING" || beforeBatch.version != version) break
                val elapsed = measureNanoTime {
                    write {
                        val manifest = manifestState()
                        if (manifest.pendingJob != job || manifest.pendingVersion != version || jobState(job)?.state != "PREPARING") return@write
                        chunk.forEach { segment ->
                            database.execSQL("INSERT OR IGNORE INTO proto_heads VALUES(?,?,?,?)", arrayOf<Any>(manifest.restoreRevision, segment, version, job))
                        }
                    }
                }
                transactions++
                maxMs = maxOf(maxMs, nanosToMicros(elapsed))
                if (jobState(job)?.state != "PREPARING") break
                completedBatches++
                afterHeadBatch?.invoke(completedBatches)
            }
            val finalizePrepareMs = nanosToMicros(measureNanoTime {
                write {
                    val manifest = manifestState()
                    val prepared = countPreparedHeads(job, version)
                    if (manifest.pendingJob == job && manifest.pendingVersion == version && jobState(job)?.state == "PREPARING" && prepared == segments.size) {
                        database.execSQL("UPDATE proto_jobs SET state='PREPARED',prepared_segments=? WHERE id=? AND state='PREPARING'", arrayOf<Any>(prepared, job))
                    }
                }
            })
            maxMs = maxOf(maxMs, finalizePrepareMs)
            transactions++
            return PreparationMetrics(jobState(job)?.state == "PREPARED", transactions, maxMs)
        }

        /** Atomically make the durable identity visible to the preparation worker; retries reuse it. */
        fun reservePreparing(job: String): Long? {
            write {
                val manifest = manifestState()
                val current = jobState(job) ?: return@write
                if (current.state == "PREPARING" || current.state == "PREPARED" || current.state == "PUBLISHED") return@write
                if (current.state != "READY" || (manifest.pendingJob != null && manifest.pendingJob != job)) return@write
                if (current.targetSource != manifest.sourceRevision || current.targetSource <= manifest.publishedSourceRevision ||
                    current.targetRestore != manifest.restoreRevision || current.targetRetention != manifest.retentionRevision) return@write
                val next = manifest.nextVersion
                database.execSQL("UPDATE proto_manifest SET pending_job=?,pending_version=?,next_version=next_version+1 WHERE id=1 AND pending_job IS NULL AND next_version=?",
                    arrayOf<Any>(job, next, next))
                val reserved = database.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) == 1 }
                if (!reserved) return@write
                database.execSQL("UPDATE proto_jobs SET state='PREPARING',version=? WHERE id=? AND state='READY'", arrayOf<Any>(next, job))
            }
            return jobState(job)?.takeIf { it.state == "PREPARING" }?.version
        }

        fun publish(job: String, crashAfterCommit: Boolean = false): PublishMetrics {
            val manifestSegments = segmentManifest(job)
            if (manifestSegments.isEmpty()) return PublishMetrics(false, 0, 0, 0, 0)
            val preparation = preparePublish(job)
            val prepareTransactions = preparation.transactions
            val prepareMaxMicros = preparation.maxTransactionMicros
            if (!preparation.complete) return PublishMetrics(false, prepareTransactions, prepareMaxMicros, 0, 0)
            var published = false
            var headRows = 0
            val finalMs = nanosToMicros(measureNanoTime {
                write {
                    val row = jobState(job) ?: return@write
                    if (row.state == "PUBLISHED") { published = true; return@write }
                    val manifest = manifestState()
                    val version = row.version ?: return@write
                    if (row.state != "PREPARED" || manifest.pendingJob != job || manifest.pendingVersion != version ||
                        row.targetSource != manifest.sourceRevision || row.targetSource <= manifest.publishedSourceRevision || row.targetRestore != manifest.restoreRevision ||
                        row.targetRetention != manifest.retentionRevision || row.expectedSegments != manifestSegments.size || row.preparedSegments != row.expectedSegments) return@write
                    headRows = manifestSegments.size
                    // This is the bounded atomic publication point: all changed segment heads are
                    // already durable but invisible; only one manifest pointer and one job state flip.
                    database.execSQL("UPDATE proto_manifest SET published=?,published_source_rev=?,pending_job=NULL,pending_version=NULL WHERE id=1 AND published=? AND pending_job=? AND pending_version=?",
                        arrayOf<Any>(version, row.targetSource, manifest.published, job, version))
                    val pointerChanged = database.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) == 1 }
                    if (!pointerChanged) return@write
                    database.execSQL("UPDATE proto_jobs SET state='PUBLISHED' WHERE id=? AND state='PREPARED'", arrayOf(job))
                    published = jobState(job)?.state == "PUBLISHED" && manifestState().published == version
                }
            })
            if (published && crashAfterCommit) throw SimulatedCrash()
            return PublishMetrics(published, prepareTransactions, prepareMaxMicros, finalMs, headRows)
        }

        fun snapshot(): ReadSnapshot = database.rawQuery("SELECT published,restore_rev,retention_rev FROM proto_manifest WHERE id=1", null).use { c ->
            check(c.moveToFirst()); ReadSnapshot(c.getLong(0), c.getLong(1), c.getLong(2))
        }

        fun readAt(snapshot: ReadSnapshot): List<Row> = database.rawQuery(
            """WITH data AS (${readSql()})
               SELECT m.restore_rev,m.retention_rev,d.segment,d.source,d.sample,d.value,d.duplicate
               FROM proto_manifest m LEFT JOIN data d ON 1=1 WHERE m.id=1
               ORDER BY d.segment,d.source,d.sample""",
            arrayOf(snapshot.version.toString(), snapshot.restoreRevision.toString())
        ).use { c ->
            check(c.moveToFirst()) { "read snapshot query returned no manifest row" }
            check(c.getLong(0) == snapshot.restoreRevision && c.getLong(1) == snapshot.retentionRevision) {
                "read snapshot was invalidated by restore or retention"
            }
            buildList {
                do { if (!c.isNull(2)) add(Row(c.getInt(2), c.getString(3), c.getString(4), c.getInt(5), c.getInt(6) != 0)) }
                while (c.moveToNext())
            }
        }

        fun readAt(version: Long): List<Row> {
            val snapshot = database.rawQuery("SELECT ?,restore_rev,retention_rev FROM proto_manifest WHERE id=1", arrayOf(version.toString())).use { c ->
                check(c.moveToFirst()); ReadSnapshot(c.getLong(0), c.getLong(1), c.getLong(2))
            }
            return readAt(snapshot)
        }

        fun read(): List<Row> = readAt(snapshot())

        fun readCursor(snapshot: ReadSnapshot): android.database.Cursor = database.rawQuery(
            "WITH data AS (${readSql()}) SELECT segment,source,sample,value,duplicate FROM data ORDER BY segment,source,sample",
            arrayOf(snapshot.version.toString(), snapshot.restoreRevision.toString())
        )

        fun publishedHeadOwnersAt(snapshot: ReadSnapshot): Map<Int, PublicationOwner> = database.rawQuery(
            """SELECT h.segment,h.version,h.job FROM proto_heads h
               JOIN proto_jobs j ON j.id=h.job AND j.version=h.version AND j.state='PUBLISHED'
               WHERE h.restore_rev=? AND h.version<=? AND h.version=(
                 SELECT MAX(h2.version) FROM proto_heads h2
                 JOIN proto_jobs j2 ON j2.id=h2.job AND j2.version=h2.version AND j2.state='PUBLISHED'
                 WHERE h2.segment=h.segment AND h2.restore_rev=? AND h2.version<=?
               ) ORDER BY h.segment""",
            arrayOf(snapshot.restoreRevision.toString(), snapshot.version.toString(),
                snapshot.restoreRevision.toString(), snapshot.version.toString())
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getInt(0), PublicationOwner(cursor.getLong(1), cursor.getString(2)))
            }
        }

        fun rowsForJob(job: String, segment: Int): List<Row> = database.rawQuery(
            "SELECT segment,source,sample,value,duplicate FROM proto_stage WHERE job=? AND segment=? ORDER BY source,sample",
            arrayOf(job, segment.toString())
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(rowFromCursor(cursor)) } }

        fun countAt(snapshot: ReadSnapshot): Long = countsAndValidateSnapshot(snapshot).values.sum()

        fun countsBySegmentAt(snapshot: ReadSnapshot): Map<Int, Long> = countsAndValidateSnapshot(snapshot)

        /**
         * Counts use durable sealed segment manifests instead of expanding and sorting every visible
         * row through readSql(). Selected heads and the manifest revision are still resolved by one
         * statement, so these summaries remain pinned to the same publication/restore snapshot.
         */
        private fun countsAndValidateSnapshot(snapshot: ReadSnapshot): Map<Int, Long> = database.rawQuery(
            """WITH v AS (SELECT CAST(? AS INTEGER) published, CAST(? AS INTEGER) restore_rev), selected AS (
                 SELECT h.segment, MAX(h.version) AS version FROM proto_heads h
                   JOIN proto_jobs j ON j.id=h.job AND j.version=h.version AND j.state='PUBLISHED'
                   JOIN v ON h.version<=v.published AND h.restore_rev=v.restore_rev GROUP BY h.segment
               ), counts AS (
                 SELECT b.segment,COUNT(*) AS row_count FROM proto_base b
                   WHERE b.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
                     AND NOT EXISTS (SELECT 1 FROM selected s WHERE s.segment=b.segment)
                   GROUP BY b.segment
                 UNION ALL
                 SELECT s.segment,js.expected_count FROM selected s
                   JOIN proto_heads h ON h.segment=s.segment AND h.version=s.version
                     AND h.restore_rev=(SELECT restore_rev FROM v)
                   JOIN proto_job_segments js ON js.job=h.job AND js.segment=s.segment AND js.state='READY'
                   WHERE s.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
                     AND js.expected_count>0
                 UNION ALL
                 SELECT -1,COUNT(*) FROM proto_live HAVING COUNT(*)>0
               )
               SELECT m.restore_rev,m.retention_rev,c.segment,c.row_count
               FROM proto_manifest m LEFT JOIN counts c ON 1=1 WHERE m.id=1 ORDER BY c.segment""",
            arrayOf(snapshot.version.toString(), snapshot.restoreRevision.toString())
        ).use { cursor ->
            check(cursor.moveToFirst()) { "count snapshot query returned no manifest row" }
            check(cursor.getLong(0) == snapshot.restoreRevision && cursor.getLong(1) == snapshot.retentionRevision) {
                "read snapshot was invalidated by restore or retention"
            }
            buildMap { do { if (!cursor.isNull(2)) put(cursor.getInt(2), cursor.getLong(3)) } while (cursor.moveToNext()) }
        }

        private fun readSql() =
            """WITH v AS (SELECT CAST(? AS INTEGER) AS published, CAST(? AS INTEGER) AS restore_rev), selected AS (
               SELECT h.segment, MAX(h.version) AS version FROM proto_heads h
                 JOIN proto_jobs j ON j.id=h.job AND j.version=h.version AND j.state='PUBLISHED'
                 JOIN v ON h.version <= v.published AND h.restore_rev=v.restore_rev
                 GROUP BY h.segment
               ), live AS (SELECT -1 segment,'live' source,sample, value,0 duplicate FROM proto_live)
               SELECT b.segment,b.source,b.sample,b.value,b.duplicate FROM proto_base b
                 WHERE b.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
                   AND NOT EXISTS (SELECT 1 FROM selected s WHERE s.segment=b.segment)
               UNION ALL
               SELECT st.segment,st.source,st.sample,st.value,st.duplicate FROM proto_stage st JOIN selected s ON s.segment=st.segment
                 JOIN proto_heads h ON h.segment=s.segment AND h.version=s.version AND h.job=st.job AND h.restore_rev=(SELECT restore_rev FROM v)
                 WHERE st.segment >= (SELECT retention_floor FROM proto_manifest WHERE id=1)
               UNION ALL SELECT segment,source,sample,value,duplicate FROM live"""

        fun publishedVersion(): Long = database.rawQuery("SELECT published FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun restoreRevision(): Long = database.rawQuery("SELECT restore_rev FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun retentionRevision(): Long = database.rawQuery("SELECT retention_rev FROM proto_manifest WHERE id=1", null).use { it.moveToFirst(); it.getLong(0) }
        fun addLive(sample: String, value: Int) { database.execSQL("INSERT INTO proto_live VALUES(?,?)", arrayOf<Any>(sample, value)) }
        fun advanceSourceRevision() = write {
            invalidatePendingPublication()
            database.execSQL("UPDATE proto_manifest SET source_rev=source_rev+1 WHERE id=1")
        }
        fun restore(rows: List<Row>) = write {
            invalidatePendingPublication()
            database.execSQL("DELETE FROM proto_base")
            rows.forEach { insertBase(it) }
            database.execSQL("UPDATE proto_manifest SET published=0,source_rev=0,published_source_rev=0,restore_rev=restore_rev+1,pending_job=NULL,pending_version=NULL WHERE id=1")
        }
        fun advanceRetentionFloor(floor: Int) = write {
            invalidatePendingPublication()
            database.execSQL("DELETE FROM proto_base WHERE segment<?", arrayOf(floor))
            database.execSQL("UPDATE proto_manifest SET retention_floor=?,retention_rev=retention_rev+1 WHERE id=1", arrayOf(floor))
        }
        private fun invalidatePendingPublication() {
            val pending = manifestState().pendingJob ?: return
            database.execSQL("UPDATE proto_jobs SET state='STALE' WHERE id=? AND state IN ('PREPARING','PREPARED')", arrayOf(pending))
            database.execSQL("UPDATE proto_manifest SET pending_job=NULL,pending_version=NULL WHERE id=1 AND pending_job=?", arrayOf(pending))
        }
        fun rowsStaged(job: String): Long = database.rawQuery("SELECT COUNT(*) FROM proto_stage WHERE job=?", arrayOf(job)).use { it.moveToFirst(); it.getLong(0) }

        private fun segmentManifest(job: String): List<Segment> = database.rawQuery(
            "SELECT segment,expected_count,expected_digest,state FROM proto_job_segments WHERE job=? ORDER BY segment", arrayOf(job)
        ).use { c -> buildList { while (c.moveToNext()) add(Segment(c.getInt(0), c.getLong(1), c.getString(2), c.getString(3))) } }

        private fun segmentState(job: String, segment: Int): String? = database.rawQuery(
            "SELECT state FROM proto_job_segments WHERE job=? AND segment=?", arrayOf(job, segment.toString())
        ).use { if (it.moveToFirst()) it.getString(0) else null }

        private fun jobState(job: String): JobState? = database.rawQuery(
            "SELECT state,target_source,target_restore,target_retention,version,expected_segments,prepared_segments FROM proto_jobs WHERE id=?", arrayOf(job)
        ).use { c -> if (!c.moveToFirst()) null else JobState(c.getString(0), c.getLong(1), c.getLong(2), c.getLong(3), if (c.isNull(4)) null else c.getLong(4), c.getInt(5), c.getInt(6)) }

        private fun manifestState(): ManifestState = database.rawQuery(
            "SELECT published,next_version,source_rev,published_source_rev,restore_rev,retention_rev,retention_floor,pending_job,pending_version FROM proto_manifest WHERE id=1", null
        ).use { c -> check(c.moveToFirst()); ManifestState(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getInt(6), c.getString(7), if (c.isNull(8)) null else c.getLong(8)) }

        fun jobVersion(job: String): Long? = jobState(job)?.version

        private fun countPreparedHeads(job: String, version: Long): Int = database.rawQuery(
            "SELECT COUNT(*) FROM proto_heads WHERE job=? AND version=?", arrayOf(job, version.toString())
        ).use { check(it.moveToFirst()); it.getInt(0) }

        fun segmentDigest(job: String, segment: Int): String = database.rawQuery(
            "SELECT source,sample,value,duplicate FROM proto_stage WHERE job=? AND segment=? ORDER BY source,sample", arrayOf(job, segment.toString())
        ).use { c -> digest(buildList { while (c.moveToNext()) add(Row(segment, c.getString(0), c.getString(1), c.getInt(2), c.getInt(3) != 0)) }) }

        private fun stagedRowEquals(job: String, segment: Int, expected: Row): Boolean = database.rawQuery(
            "SELECT value,duplicate FROM proto_stage WHERE job=? AND segment=? AND source=? AND sample=?",
            arrayOf(job, segment.toString(), expected.source, expected.sample)
        ).use { c -> c.moveToFirst() && c.getInt(0) == expected.value && c.getInt(1) == if (expected.duplicate) 1 else 0 }

        private fun nanosToMicros(nanos: Long): Long = TimeUnit.NANOSECONDS.toMicros(nanos)

        private fun segmentMatches(job: String, segment: Int, expectedCount: Long, expectedDigest: String): Boolean {
            val rows = database.rawQuery("SELECT source,sample,value,duplicate FROM proto_stage WHERE job=? AND segment=? ORDER BY source,sample", arrayOf(job, segment.toString())).use { c ->
                buildList { while (c.moveToNext()) add(Row(segment, c.getString(0), c.getString(1), c.getInt(2), c.getInt(3) != 0)) }
            }
            return rows.size.toLong() == expectedCount && digest(rows) == expectedDigest
        }

        private fun insertBase(r: Row) { database.execSQL("INSERT INTO proto_base VALUES(?,?,?,?,?)", arrayOf<Any>(r.segment, r.source, r.sample, r.value, if (r.duplicate) 1 else 0)) }
        private inline fun write(block: () -> Unit) { database.beginTransactionNonExclusive(); try { block(); database.setTransactionSuccessful() } finally { database.endTransaction() } }
    }
}

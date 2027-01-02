package de.pulselibre

import android.content.Context
import android.content.ContextWrapper
import android.os.CancellationSignal
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * AP2 delta regressions for the shared DiagnosticsCollector single-worker gate:
 * old wrapper cleanup after re-admission, parallel requests, mixed full/lookup diagnostics,
 * timeout/cancel before and during execution, busy release only at real task end and bounded queueing.
 */
@RunWith(AndroidJUnit4::class)
class DiagnosticsCollectorSingleWorkerDeltaInstrumentedTest {
    private class IsolatedContext(base: Context, private val root: File) : ContextWrapper(base) {
        override fun getFilesDir(): File = root
        override fun getCacheDir(): File = root
        override fun getDatabasePath(name: String): File = File(root, name)
    }

    private val key = "a".repeat(64)

    private fun awaitWorkerIdle(context: Context) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var idle = false
        while (System.nanoTime() < deadline && !idle) {
            val probe = DiagnosticsCollector.lookupEventPersistence(
                context, key, timeoutMs = 200L,
                read = EventPersistenceReadPort { _, _ ->
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "idle-probe")
                },
            )
            idle = probe.status == EventPersistenceStatus.FOUND
            if (!idle) Thread.sleep(5)
        }
        assertTrue("diagnostic worker must return to idle", idle)
    }

    @Test fun staleWrapperCleanupAfterCompletedLookupCannotAllowSecondAdmission() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-delta-wrapper-").toFile()
        val context = IsolatedContext(base, root)
        try {
            repeat(80) { round ->
                awaitWorkerIdle(context)
                val warmup = DiagnosticsCollector.lookupEventPersistence(
                    context, key, timeoutMs = 500L,
                    read = EventPersistenceReadPort { _, _ ->
                        EventPersistenceResult(EventPersistenceStatus.FOUND, "warmup")
                    },
                )
                assertEquals("round $round warmup", EventPersistenceStatus.FOUND, warmup.status)

                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val blockedResult = AtomicReference<EventPersistenceResult?>(null)
                val blocker = Thread({
                    try {
                        blockedResult.set(
                            DiagnosticsCollector.lookupEventPersistence(
                                context, key, timeoutMs = 5_000L,
                                read = EventPersistenceReadPort { _, _ ->
                                    entered.countDown()
                                    release.await(5, TimeUnit.SECONDS)
                                    finished.countDown()
                                    EventPersistenceResult(EventPersistenceStatus.FOUND, "blocked")
                                },
                            )
                        )
                    } catch (failure: Throwable) {
                        blockedResult.set(EventPersistenceResult(
                            EventPersistenceStatus.UNAVAILABLE, failure.javaClass.simpleName.take(24),
                        ))
                    }
                }, "diag-delta-blocker-$round")
                blocker.start()
                try {
                    assertTrue("round $round must enter blocking read", entered.await(2, TimeUnit.SECONDS))
                    val rejectedCalls = AtomicInteger(0)
                    val during = DiagnosticsCollector.lookupEventPersistence(
                        context, key, timeoutMs = 80L,
                        read = EventPersistenceReadPort { _, _ ->
                            rejectedCalls.incrementAndGet()
                            EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                        },
                    )
                    assertEquals(
                        "round $round stale wrapper cleanup must not clear busy of admitted task",
                        EventPersistenceStatus.BUSY, during.status,
                    )
                    assertEquals("previous_read_active", during.reasonCode)
                    assertEquals("no queued read may execute while busy", 0, rejectedCalls.get())
                } finally {
                    release.countDown()
                    blocker.join(5_000L)
                }
                assertTrue("round $round blocker must finish", finished.await(2, TimeUnit.SECONDS))
                assertEquals("round $round blocked lookup", EventPersistenceStatus.FOUND, blockedResult.get()?.status)
            }
        } finally {
            awaitWorkerIdle(context)
            root.deleteRecursively()
        }
    }

    @Test fun parallelAndMixedDiagnosticRequestsShareOneWorkerWithoutQueueGrowth() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-delta-mixed-").toFile()
        val context = IsolatedContext(base, root)
        val releaseFull = CountDownLatch(1)
        val enteredFull = CountDownLatch(1)
        val finishedFull = CountDownLatch(1)
        val fullCalls = AtomicInteger(0)
        val fullResult = AtomicReference<DiagnosticsSnapshot?>(null)
        val fullThread = Thread({
            fullResult.set(
                DiagnosticsCollector.collect(
                    context,
                    nowMs = 1_800_000_100_000L,
                    databaseReadTimeoutMs = 5_000L,
                    databaseRead = { _ ->
                        fullCalls.incrementAndGet()
                        enteredFull.countDown()
                        releaseFull.await(10, TimeUnit.SECONDS)
                        finishedFull.countDown()
                        DatabaseDiagnosticsData(integrity = "ok")
                    },
                )
            )
        }, "diag-delta-full-blocker")
        try {
            fullThread.start()
            assertTrue("full database diagnostic must enter read", enteredFull.await(2, TimeUnit.SECONDS))

            val lookupCalls = AtomicInteger(0)
            val busyLookup = DiagnosticsCollector.lookupEventPersistence(
                context, key, timeoutMs = 100L,
                read = EventPersistenceReadPort { _, _ ->
                    lookupCalls.incrementAndGet()
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                },
            )
            assertEquals(EventPersistenceStatus.BUSY, busyLookup.status)
            assertEquals("previous_read_active", busyLookup.reasonCode)

            val started = CountDownLatch(1)
            val parallelResults = java.util.Collections.synchronizedList(mutableListOf<EventPersistenceResult>())
            val requestThreads = (1..24).map {
                Thread({
                    try {
                        started.await(2, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    parallelResults += DiagnosticsCollector.lookupEventPersistence(
                        context, key, timeoutMs = 100L,
                        read = EventPersistenceReadPort { _, _ ->
                            lookupCalls.incrementAndGet()
                            EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                        },
                    )
                }, "diag-delta-parallel-lookup-$it")
            }
            requestThreads.forEach { it.start() }
            started.countDown()
            requestThreads.forEach { it.join(5_000L) }
            assertEquals("all parallel requests must return", 24, parallelResults.size)
            parallelResults.forEach { result ->
                assertEquals("busy lookup must not queue: ${result.status}", EventPersistenceStatus.BUSY, result.status)
                assertEquals("previous_read_active", result.reasonCode)
            }
            repeat(20) {
                val lookup = DiagnosticsCollector.lookupEventPersistence(
                    context, key, timeoutMs = 50L,
                    read = EventPersistenceReadPort { _, _ ->
                        lookupCalls.incrementAndGet()
                        EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                    },
                )
                assertEquals("busy lookup must not queue: ${lookup.status}", EventPersistenceStatus.BUSY, lookup.status)
                assertEquals("previous_read_active", lookup.reasonCode)
            }
            assertEquals("no lookup may run while full diagnostic is blocked", 0, lookupCalls.get())
            assertEquals("only one database task may run", 1, fullCalls.get())

            repeat(5) { attempt ->
                val repeated = DiagnosticsCollector.collect(
                    context,
                    nowMs = 1_800_000_100_001L + attempt,
                    databaseReadTimeoutMs = 50L,
                    databaseRead = { _ ->
                        fullCalls.incrementAndGet()
                        DatabaseDiagnosticsData(integrity = "must-not-run")
                    },
                )
                assertEquals("repeated full diagnostic must report busy", DatabaseDiagnosticsState.BUSY, repeated.dbStatus)
                assertEquals(1, fullCalls.get())
            }

            releaseFull.countDown()
            fullThread.join(5_000L)
            assertTrue("blocked full diagnostic must finish", finishedFull.await(2, TimeUnit.SECONDS))
            assertEquals("ok", fullResult.get()?.dbIntegrity)
            awaitWorkerIdle(context)

            // Reverse direction: blocked single-event lookup blocks full DB diagnostics too.
            val releaseLookup = CountDownLatch(1)
            val enteredLookup = CountDownLatch(1)
            val finishedLookup = CountDownLatch(1)
            val lookupBlockCalls = AtomicInteger(0)
            val lookupBlockResult = AtomicReference<EventPersistenceResult?>(null)
            val lookupThread = Thread({
                lookupBlockResult.set(
                    DiagnosticsCollector.lookupEventPersistence(
                        context, key, timeoutMs = 5_000L,
                        read = EventPersistenceReadPort { _, _ ->
                            lookupBlockCalls.incrementAndGet()
                            enteredLookup.countDown()
                            releaseLookup.await(10, TimeUnit.SECONDS)
                            finishedLookup.countDown()
                            EventPersistenceResult(EventPersistenceStatus.FOUND, "blocked-lookup")
                        },
                    )
                )
            }, "diag-delta-lookup-blocker")
            lookupThread.start()
            try {
                assertTrue("blocking lookup must enter read", enteredLookup.await(2, TimeUnit.SECONDS))
                val fullCallsWhileLookup = AtomicInteger(0)
                val busyFull = DiagnosticsCollector.collect(
                    context, nowMs = 1_800_000_101_000L, databaseReadTimeoutMs = 50L,
                    databaseRead = { _ ->
                        fullCallsWhileLookup.incrementAndGet()
                        DatabaseDiagnosticsData(integrity = "must-not-run")
                    },
                )
                assertEquals(DatabaseDiagnosticsState.BUSY, busyFull.dbStatus)
                assertEquals("full diagnostic must not queue behind lookup", 0, fullCallsWhileLookup.get())
                repeat(12) {
                    val lookup = DiagnosticsCollector.lookupEventPersistence(
                        context, key, timeoutMs = 50L,
                        read = EventPersistenceReadPort { _, _ ->
                            lookupBlockCalls.incrementAndGet()
                            EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                        },
                    )
                    assertEquals(EventPersistenceStatus.BUSY, lookup.status)
                    assertEquals("previous_read_active", lookup.reasonCode)
                }
                assertEquals(1, lookupBlockCalls.get())
            } finally {
                releaseLookup.countDown()
                lookupThread.join(5_000L)
            }
            assertTrue("blocked lookup must finish", finishedLookup.await(2, TimeUnit.SECONDS))
            assertEquals(EventPersistenceStatus.FOUND, lookupBlockResult.get()?.status)
            awaitWorkerIdle(context)
            assertEquals(
                "single daemon diagnostic worker expected",
                1,
                Thread.getAllStackTraces().keys.count { it.name == "diagnostics-database-read" && it.isAlive },
            )
        } finally {
            releaseFull.countDown()
            finishedFull.await(2, TimeUnit.SECONDS)
            awaitWorkerIdle(context)
            root.deleteRecursively()
        }
    }

    @Test fun timeoutBeforeAndDuringExecutionCancelsSignalAndKeepsBusyUntilRealTaskEnd() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory(base.cacheDir.toPath(), "diag-delta-timeout-").toFile()
        val context = IsolatedContext(base, root)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val signalSeen = AtomicReference<CancellationSignal?>(null)
        val calls = AtomicInteger(0)
        try {
            // Cancellation before execution: canceled signal must short-circuit before any DB open/read.
            val preCancelled = CancellationSignal().apply { cancel() }
            val before = DatabaseEventPersistenceReadPort(context).lookup(key, preCancelled)
            assertEquals(EventPersistenceStatus.CANCELLED, before.status)
            assertEquals("cancelled", before.reasonCode)

            // Disabled budget before execution: no injected port call.
            val zeroCalls = AtomicInteger(0)
            val disabled = DiagnosticsCollector.lookupEventPersistence(
                context, key, timeoutMs = 0L,
                read = EventPersistenceReadPort { _, _ ->
                    zeroCalls.incrementAndGet()
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                },
            )
            assertEquals(EventPersistenceStatus.TIMEOUT, disabled.status)
            assertEquals("budget_disabled", disabled.reasonCode)
            assertEquals(0, zeroCalls.get())

            // Timeout during execution: signal canceled, busy held until the actual blocked call returns.
            val timedOut = DiagnosticsCollector.lookupEventPersistence(
                context, key, timeoutMs = 120L,
                read = EventPersistenceReadPort { _, signal ->
                    calls.incrementAndGet()
                    signalSeen.set(signal)
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    finished.countDown()
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "late")
                },
            )
            assertEquals(EventPersistenceStatus.TIMEOUT, timedOut.status)
            assertEquals("timeout", timedOut.reasonCode)
            assertTrue("blocked read must start", entered.await(1, TimeUnit.SECONDS))
            assertTrue("signal must be canceled on timeout", signalSeen.get()?.isCanceled == true)
            assertFalse("busy must not release before real task end", finished.await(50, TimeUnit.MILLISECONDS))

            repeat(10) {
                val busy = DiagnosticsCollector.lookupEventPersistence(
                    context, key, timeoutMs = 80L,
                    read = EventPersistenceReadPort { _, _ ->
                        calls.incrementAndGet()
                        EventPersistenceResult(EventPersistenceStatus.FOUND, "must-not-run")
                    },
                )
                assertEquals(EventPersistenceStatus.BUSY, busy.status)
                assertEquals("previous_read_active", busy.reasonCode)
            }
            var fullCalls = 0
            val busyCollect = DiagnosticsCollector.collect(
                context, nowMs = 1_800_000_200_000L, databaseReadTimeoutMs = 80L,
                databaseRead = { _ ->
                    fullCalls++
                    DatabaseDiagnosticsData(integrity = "must-not-run")
                },
            )
            assertEquals(DatabaseDiagnosticsState.BUSY, busyCollect.dbStatus)
            assertEquals(0, fullCalls)
            assertEquals("only the original timed-out task may run", 1, calls.get())

            release.countDown()
            assertTrue("actual task must finish", finished.await(5, TimeUnit.SECONDS))
            awaitWorkerIdle(context)
            val recovered = DiagnosticsCollector.lookupEventPersistence(
                context, key, timeoutMs = 500L,
                read = EventPersistenceReadPort { _, _ ->
                    EventPersistenceResult(EventPersistenceStatus.FOUND, "recovered")
                },
            )
            assertEquals(EventPersistenceStatus.FOUND, recovered.status)
            assertEquals("recovered", recovered.reasonCode)
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            finished.await(5, TimeUnit.SECONDS)
            awaitWorkerIdle(context)
            root.deleteRecursively()
        }
    }
}

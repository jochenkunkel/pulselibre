package de.pulselibre.gamification

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import de.pulselibre.AppSettingsBackup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Deterministic multi-controller store-race regression; no sleeps or product data. */
@RunWith(AndroidJUnit4::class)
class GamificationG810Q2InstrumentedTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var context: GamificationTestContext
    private lateinit var store: GamificationStore
    private val zone = ZoneId.of("UTC")
    private val day = LocalDate.of(2026, 12, 27)
    private val now = day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        context = GamificationTestContext(base)
        store = GamificationStore(context)
    }

    @After
    fun tearDown() {
        context.clear()
    }

    @Test
    fun staleCapReconciliationReloadsAndPreservesNewerAcceptedChallenge() {
        val s1 = GamificationState.newInstall(day, 10_000)
        assertTrue(store.save(s1))

        val providerCalls = AtomicInteger()
        val aReachedCapRead = CountDownLatch(1)
        val resumeA = CountDownLatch(1)
        val controllerA = GamificationController(
            store = store,
            readPort = FakeGamificationReadPort(),
            zoneProvider = { zone },
            nowProvider = { now },
            dynamicCapProvider = {
                if (providerCalls.incrementAndGet() == 1) {
                    aReachedCapRead.countDown()
                    check(resumeA.await(5, TimeUnit.SECONDS))
                }
                12_000
            },
        )
        val resultA = AtomicReference<GamificationOutcome<GamificationState>?>(null)
        val threadA = Thread { resultA.set(controllerA.loadState()) }
        threadA.start()
        assertTrue("A did not pause after reading S1", aReachedCapRead.await(5, TimeUnit.SECONDS))

        val rule = ChallengeRule(
            ruleId = "g810-race-accepted",
            category = "synthetic race",
            title = "Accepted while A waits",
            description = "S2 must survive A's later cap reconciliation",
            period = PeriodSpec.month(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0)),
        )
        val controllerB = GamificationController(store, FakeGamificationReadPort(), { zone }, { now })
        val accepted = controllerB.acceptRule(rule)
        assertTrue("B failed to persist S2", accepted is GamificationOutcome.Success)
        assertEquals(1, (store.load() as GamificationStore.Load.Loaded).state.instances.size)

        resumeA.countDown()
        threadA.join(5_000)
        assertTrue("A did not finish", !threadA.isAlive)
        assertTrue(resultA.get() is GamificationOutcome.Success)

        val persisted = (store.load() as GamificationStore.Load.Loaded).state
        assertEquals(12_000, persisted.preferences.stepDynamicCap)
        assertEquals(listOf("g810-race-accepted"), persisted.instances.map { it.snapshot.rule.ruleId })
        val returnedByA = (resultA.get() as GamificationOutcome.Success).value
        assertEquals(persisted, returnedByA)
    }

    @Test
    fun concurrentWritesFromSeparateControllersPreserveBothRulesAndPreferenceEdits() {
        val controllerA = GamificationController(store, FakeGamificationReadPort(), { zone }, { now })
        val controllerB = GamificationController(store, FakeGamificationReadPort(), { zone }, { now })
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val outcomes = arrayOfNulls<GamificationOutcome<GamificationState>>(2)
        val rules = listOf("g810-concurrent-a", "g810-concurrent-b").map { id ->
            ChallengeRule(
                ruleId = id,
                category = "synthetic race",
                title = id,
                description = "independent controller write",
                period = PeriodSpec.day(),
                goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0)),
            )
        }
        val writers = listOf(
            Thread {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                outcomes[0] = controllerA.saveCustomRule(rules[0])
            },
            Thread {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                outcomes[1] = controllerB.saveCustomRule(rules[1])
            },
        )
        writers.forEach(Thread::start)
        assertTrue("writers did not rendezvous", ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        writers.forEach { it.join(5_000) }

        assertTrue("a writer did not finish", writers.none { it.isAlive })
        assertTrue(outcomes.all { it is GamificationOutcome.Success })
        var persisted = (store.load() as GamificationStore.Load.Loaded).state
        assertEquals(setOf("g810-concurrent-a", "g810-concurrent-b"), persisted.customRules.map { it.ruleId }.toSet())

        val preferenceReady = CountDownLatch(2)
        val preferenceStart = CountDownLatch(1)
        val preferenceOutcomes = arrayOfNulls<GamificationOutcome<GamificationState>>(2)
        val preferenceWriters = listOf(
            Thread {
                preferenceReady.countDown()
                check(preferenceStart.await(5, TimeUnit.SECONDS))
                preferenceOutcomes[0] = controllerA.updatePreferences { it.copy(gamificationEnabled = false) }
            },
            Thread {
                preferenceReady.countDown()
                check(preferenceStart.await(5, TimeUnit.SECONDS))
                preferenceOutcomes[1] = controllerB.updatePreferences { it.copy(showOnHome = false) }
            },
        )
        preferenceWriters.forEach(Thread::start)
        assertTrue("preference writers did not rendezvous", preferenceReady.await(5, TimeUnit.SECONDS))
        preferenceStart.countDown()
        preferenceWriters.forEach { it.join(5_000) }

        assertTrue("a preference writer did not finish", preferenceWriters.none { it.isAlive })
        assertTrue(preferenceOutcomes.all { it is GamificationOutcome.Success })
        persisted = (store.load() as GamificationStore.Load.Loaded).state
        assertEquals(false, persisted.preferences.gamificationEnabled)
        assertEquals(false, persisted.preferences.showOnHome)
    }

    @Test
    fun eightConcurrentIndependentControllerSavesPreserveEveryAcceptedRule() {
        val count = 8
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)
        val outcomes = arrayOfNulls<GamificationOutcome<GamificationState>>(count)
        val controllers = (0 until count).map {
            GamificationController(store, FakeGamificationReadPort(), { zone }, { now })
        }
        val rules = (0 until count).map { index ->
            ChallengeRule(
                ruleId = "g89-concurrent-$index",
                category = "synthetic independent concurrency",
                title = "Concurrent rule $index",
                description = "Every accepted write must survive the shared store lock",
                period = PeriodSpec.day(),
                goals = listOf(GoalSpec("steps-$index", GoalKind.STEPS, 10_000.0)),
            )
        }
        val writers = controllers.mapIndexed { index, controller ->
            Thread {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                outcomes[index] = controller.saveCustomRule(rules[index])
            }
        }

        writers.forEach(Thread::start)
        assertTrue("writers did not rendezvous", ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        writers.forEach { it.join(5_000) }

        assertTrue("a writer did not finish", writers.none { it.isAlive })
        assertTrue("every independent save must succeed", outcomes.all { it is GamificationOutcome.Success })
        val persisted = (store.load() as GamificationStore.Load.Loaded).state
        assertEquals(rules.map { it.ruleId }.toSet(), persisted.customRules.map { it.ruleId }.toSet())
    }

    @Test
    fun backupExportSnapshotsGamificationAndCanonicalCapBeforeConcurrentWrites() {
        assertTrue(store.save(GamificationState.newInstall(day, 10_000)))
        assertTrue(de.pulselibre.StepGoalSettings.saveDynamicCap(context, 10_000))

        val emitted = CountDownLatch(1)
        val resumeExport = CountDownLatch(1)
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val exportFailure = AtomicReference<Throwable?>(null)
        val exporter = Thread {
            try {
                AppSettingsBackup.export(context) { line ->
                    lines += line
                    if (org.json.JSONObject(line).optString("store") == GamificationStore.STORE &&
                        emitted.count == 1L
                    ) {
                        emitted.countDown()
                        check(resumeExport.await(5, TimeUnit.SECONDS))
                    }
                }
            } catch (failure: Throwable) {
                exportFailure.set(failure)
            }
        }
        exporter.start()
        assertTrue("export did not reach gamification entry", emitted.await(5, TimeUnit.SECONDS))

        val newerRule = ChallengeRule(
            ruleId = "g810-export-newer",
            category = "synthetic backup race",
            title = "newer",
            description = "must not leak into the earlier backup snapshot",
            period = PeriodSpec.day(),
            goals = listOf(GoalSpec("steps", GoalKind.STEPS, 10_000.0)),
        )
        val writer = GamificationController(store, FakeGamificationReadPort(), { zone }, { now })
        assertTrue(writer.saveCustomRule(newerRule) is GamificationOutcome.Success)
        assertTrue(de.pulselibre.StepGoalSettings.saveDynamicCap(context, 12_000))

        resumeExport.countDown()
        exporter.join(5_000)
        assertTrue("export did not finish", !exporter.isAlive)
        assertEquals(null, exportFailure.get())

        val restoredContext = GamificationTestContext(base)
        try {
            AppSettingsBackup.restore(restoredContext, AppSettingsBackup.validateAll(lines.asSequence()))
            val restored = (GamificationStore(restoredContext).load() as GamificationStore.Load.Loaded).state
            assertTrue(restored.customRules.isEmpty())
            assertEquals(10_000, de.pulselibre.StepGoalSettings.dynamicCap(restoredContext))
        } finally {
            restoredContext.clear()
        }
    }
}

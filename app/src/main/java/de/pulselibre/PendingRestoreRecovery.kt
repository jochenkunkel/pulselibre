package de.pulselibre

import android.content.Context

/**
 * S25 06.12.: rolling back an interrupted restore copied the whole database inside Application.onCreate. That took
 * longer than Android's startup limit, the process was killed ("BIND APPLICATION ANR") before the rollback finished,
 * and every later start repeated it: the app never opened again. The rollback now runs on its own thread; until it is
 * done the screens show a waiting notice and services, workers and receivers do not touch the database.
 */
object PendingRestoreRecovery {
    @Volatile private var running = false
    @Volatile var failed: Throwable? = null
        private set

    val isRunning: Boolean get() = running

    fun start(context: Context, recover: (Context) -> Unit = DatabaseBackup::recoverPendingRestore) {
        val app = context.applicationContext
        if (!DatabaseRestoreJournal.isPending(app)) return
        running = true
        Thread({
            try { recover(app) } catch (t: Throwable) { failed = t } finally { running = false }
        }, "pending-restore-recovery").start()
    }
}

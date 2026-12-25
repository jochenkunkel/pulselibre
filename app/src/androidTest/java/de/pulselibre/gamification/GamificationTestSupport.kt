package de.pulselibre.gamification

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.UUID

/** Isolated context (own preference namespace, files, caches) so tests never mutate the real app stores. */
internal class GamificationTestContext(
    private val base: Context,
) : ContextWrapper(base) {
    private val prefix = "gamification-test-${UUID.randomUUID()}-"
    private val root: File = java.nio.file.Files.createTempDirectory(base.cacheDir.toPath(), "gamification-test").toFile()

    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = root
    override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
    override fun getNoBackupFilesDir(): File = File(root, "no-backup").apply { mkdirs() }
    override fun getDatabasePath(name: String): File = File(root, name)
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        base.getSharedPreferences(prefix + name, mode)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)
    override fun openOrCreateDatabase(
        name: String,
        mode: Int,
        factory: SQLiteDatabase.CursorFactory?,
        errorHandler: DatabaseErrorHandler?,
    ): SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).absolutePath, factory, errorHandler)

    fun clear() {
        base.deleteSharedPreferences(prefix + GamificationStore.STORE)
        base.deleteSharedPreferences(prefix + de.pulselibre.SpO2DisplaySettings.STORE)
        base.deleteSharedPreferences(prefix + "activity_hidden")
        base.deleteSharedPreferences(prefix + "activity_types")
        root.deleteRecursively()
    }
}

internal class FakeGamificationReadPort(
    var data: GamificationSourceData = GamificationSourceData(
        activities = emptyList(),
        dailySteps = emptyMap(),
        dailyActiveCalories = emptyMap(),
        dailyActiveMinutes = emptyMap(),
        effectiveDailyStepGoals = emptyMap(),
    ),
) : GamificationReadPort {
    val requests = ArrayList<Triple<java.time.LocalDate, java.time.LocalDate, java.time.ZoneId>>()
    var failure: RuntimeException? = null
    override fun read(from: java.time.LocalDate, to: java.time.LocalDate, zone: java.time.ZoneId): GamificationSourceData {
        requests += Triple(from, to, zone)
        failure?.let { throw it }
        return data
    }
}

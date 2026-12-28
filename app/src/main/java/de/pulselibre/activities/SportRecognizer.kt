package de.pulselibre.activities

import android.content.Context
import androidx.annotation.WorkerThread
import de.pulselibre.R
import de.pulselibre.activities.recognition.SportRecognition
import de.pulselibre.activities.recognition.SportSignalAnalyzer
import de.pulselibre.positiontracking.PositionPoint
import java.io.File

/**
 * #815: Sport Intelligence 2.3 (design/activity-recognition, unchanged Java core) wired into the app.
 *
 * Data adapter – only verified athlete/band signals go into the athlete windows; the phone track stays separate context:
 *  - heart rate: band FIT `heart_rate` (origin band, measurement time), else live `bpm` (reception time) – bpm
 *  - speed: band FIT `speed` (m/s) only; phone-derived speed is never passed as athlete speed
 *  - steps: live cumulative day counter `steps` → validated increments via BandStepPatterns.increments (resets/gaps
 *    dropped, genuine zeros kept, never summed snapshots)
 *  - phone GPS: PositionPoint fixes → PhoneGpsContext with Placement.UNKNOWN (no placement is claimed)
 * Windows: 30 s, elapsed seconds from the activity start; missing values stay missing (null), nothing is interpolated.
 *
 * Learning: off by default (owner must enable it); trains only on explicit confirmation; model in noBackupFilesDir,
 * atomic save on a worker; no vectors/keys in logs. Disabled = no new examples and no personal candidates.
 */
object SportRecognizer {
    private const val PREFS = "sport_recognition"
    private const val KEY_ENABLED = "learning_enabled"
    private const val MODEL_FILE = "sport_model_v5.bin"
    private const val MODEL_MAX_BYTES = 4 * 1024 * 1024
    private var learner: SportRecognition.Learner? = null
    private val io = Any()

    fun isEnabled(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)
    fun setEnabled(c: Context, on: Boolean) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()

    private fun file(c: Context) = File(c.applicationContext.noBackupFilesDir, MODEL_FILE)

    /** Export the authoritative cached model, or strictly validate and copy the on-disk model. */
    internal fun exportModelBytes(c: Context): ByteArray? = synchronized(io) {
        val source = file(c)
        val current = learner
        // A model that was loaded as empty after an earlier parse failure must not silently become an "empty" backup.
        // Validate the persisted file even when the process cache exists; explicit training may have repaired it since.
        val persisted = if (source.isFile) {
            require(source.length() in 1..MODEL_MAX_BYTES.toLong()) { "Sportmodell fehlt oder ist zu groß" }
            source.readBytes().also(::validateModelBytes)
        } else null
        if (current == null) {
            if (persisted == null) return@synchronized null
            // Normalize supported older on-disk model versions to the current wire version in the backup.
            val loaded = SportRecognition.Learner().also { SportRecognition.load(source.toPath(), it) }
            migrateModelKeys(loaded)
            encodeCurrentModel(c, loaded)
        } else {
            encodeCurrentModel(c, current)
        }
    }

    private fun encodeCurrentModel(c: Context, model: SportRecognition.Learner): ByteArray {
        val temp = File.createTempFile("sport-backup-", ".bin", c.cacheDir)
        try {
            SportRecognition.save(temp.toPath(), model)
            require(temp.length() in 1..MODEL_MAX_BYTES.toLong()) { "Sportmodell überschreitet das Backup-Limit" }
            return temp.readBytes()
        } finally { temp.delete() }
    }

    /** Parse/validate without mutating the process learner or installed model. */
    internal fun validateModelBytes(bytes: ByteArray) {
        require(bytes.isNotEmpty() && bytes.size <= MODEL_MAX_BYTES) { "Ungültige Sportmodellgröße" }
        val temp = java.nio.file.Files.createTempFile("pulselibre-sport-model-", ".bin")
        try {
            java.nio.file.Files.write(temp, bytes)
            SportRecognition.load(temp, SportRecognition.Learner())
        } finally { java.nio.file.Files.deleteIfExists(temp) }
    }

    /** Replace or clear model state only after the new model has been fully validated and staged. */
    internal fun restoreModelBytes(c: Context, bytes: ByteArray?) = synchronized(io) {
        val destination = file(c)
        if (bytes == null) {
            check(!destination.exists() || destination.delete()) { "Sportmodell konnte nicht entfernt werden" }
            learner = null
            return@synchronized
        }
        validateModelBytes(bytes)
        val temp = java.nio.file.Files.createTempFile(destination.parentFile!!.toPath(), "sport-restore-", ".bin")
        try {
            java.nio.file.Files.write(temp, bytes)
            val restored = SportRecognition.Learner().also { SportRecognition.load(temp, it) }
            if (migrateModelKeys(restored)) SportRecognition.save(temp, restored)
            java.nio.file.Files.move(temp, destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            learner = restored
        } finally { java.nio.file.Files.deleteIfExists(temp) }
    }

    @WorkerThread
    private fun model(c: Context): SportRecognition.Learner = synchronized(io) {
        learner?.let { return@synchronized it }
        val loaded = SportRecognition.Learner()
        val f = file(c)
        // a corrupt or unsupported file leaves an empty in-memory model; the file is only replaced by the next confirmation
        if (f.isFile) try { SportRecognition.load(f.toPath(), loaded) } catch (_: Exception) {}
        if (migrateModelKeys(loaded)) {
            try { SportRecognition.save(f.toPath(), loaded) } catch (_: Exception) {}
        }
        learner = loaded
        loaded
    }

    /**
     * Rewrites pre-v2 raw activity keys stored inside personal training examples to the canonical key contract.
     * Returns true only when the learner was changed and restored successfully.
     */
    private fun migrateModelKeys(model: SportRecognition.Learner): Boolean = try {
        val snapshot = model.snapshot()
        val migrated = LinkedHashMap<String, SportRecognition.Example>()
        var changed = false
        for (example in snapshot) {
            val target = ActivityKeys.migrateModelKey(example.key)
            if (target != example.key) changed = true
            val canonical = target == example.key
            val previous = migrated[target]
            if (previous == null || canonical) {
                migrated[target] = if (canonical) example else SportRecognition.Example(target, example.sport, example.vector)
            }
        }
        if (!changed) false else {
            model.restore(migrated.values.toList())
            true
        }
    } catch (_: Exception) { false }

    @WorkerThread
    private fun persist(c: Context) = synchronized(io) {
        learner?.let { try { SportRecognition.save(file(c).toPath(), it) } catch (_: Exception) {} }
    }

    @WorkerThread
    fun referenceCount(c: Context): Int = model(c).snapshot().size

    /** Clears only the derived model (activities and manual choices stay). */
    @WorkerThread
    fun reset(c: Context) = synchronized(io) { model(c).clear(); file(c).delete(); Unit }

    /** Feature vector of one activity from the stored data, or null without usable signals. */
    @WorkerThread
    fun vector(c: Context, startMs: Long, endMs: Long, points: List<PositionPoint>): SportRecognition.Vector? =
        vector(startMs, endMs, points, DatabaseSportRecognitionSignalsReadPort(c))

    @WorkerThread
    internal fun vector(
        startMs: Long,
        endMs: Long,
        points: List<PositionPoint>,
        signalsReadPort: SportRecognitionSignalsReadPort
    ): SportRecognition.Vector? = SportSignalAnalyzer.vector(startMs, endMs, points, signalsReadPort)

    /** Suggestions for an activity (advisory only); with learning disabled the personal model is not consulted. */
    @WorkerThread
    fun match(c: Context, key: String, manual: Int?, fit: Int?, vector: SportRecognition.Vector?): SportRecognition.Result? {
        if (vector == null) return null
        val l = if (isEnabled(c)) model(c) else SportRecognition.Learner()
        return try { l.match(key, manual, fit, vector) } catch (_: Exception) { null }
    }

    /** Explicit user confirmation: replaces this activity's example (never fed from predictions). */
    @WorkerThread
    fun confirm(c: Context, key: String, sport: Int, vector: SportRecognition.Vector?) {
        if (!isEnabled(c) || vector == null || SportCatalog.of(sport)?.selectable != true) return
        try { model(c).confirm(key, sport, vector); persist(c) } catch (_: Exception) {}
    }

    @WorkerThread
    fun forget(c: Context, vararg keys: String) {
        val l = model(c); keys.forEach { l.remove(it) }; persist(c)
    }

    /** Localized, comprehensible reason (no score, no probability). */
    fun reason(c: Context, candidate: SportRecognition.Candidate): String = c.getString(when {
        candidate.source == SportRecognition.Source.PERSONAL -> R.string.sport_reason_personal
        candidate.reason.contains("ascent") -> R.string.sport_reason_ascent
        candidate.reason.contains("cycling") -> R.string.sport_reason_cycling
        else -> R.string.sport_reason_rule
    })
}

package de.pulselibre.activities

import android.content.Context
import androidx.annotation.WorkerThread
import de.pulselibre.CirqaDatabase
import de.pulselibre.MeasurementOrigin
import de.pulselibre.R
import de.pulselibre.UnifiedMeasurements
import de.pulselibre.activities.recognition.BandStepPatterns
import de.pulselibre.activities.recognition.PhoneGpsContext
import de.pulselibre.activities.recognition.SportFeatureExtractor
import de.pulselibre.activities.recognition.SportRecognition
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
    private const val WINDOW_S = 30.0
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
            java.nio.file.Files.move(temp, destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            learner = restored
        } finally { java.nio.file.Files.deleteIfExists(temp) }
    }

    @WorkerThread
    private fun model(c: Context): SportRecognition.Learner = synchronized(io) {
        learner ?: SportRecognition.Learner().also { l ->
            val f = file(c)
            // a corrupt or unsupported file leaves an empty in-memory model; the file is only replaced by the next confirmation
            if (f.isFile) try { SportRecognition.load(f.toPath(), l) } catch (_: Exception) {}
            learner = l
        }
    }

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
    fun vector(c: Context, startMs: Long, endMs: Long, points: List<PositionPoint>): SportRecognition.Vector? {
        if (endMs <= startMs) return null
        val duration = (endMs - startMs) / 1000.0
        val (hr, speed, steps) = try {
            CirqaDatabase(c).use { db ->
                val u = UnifiedMeasurements(db.readableDatabase)
                val band = u.points(MeasurementOrigin.BAND, "heart_rate", startMs, endMs)
                Triple(band.ifEmpty { u.points(MeasurementOrigin.LIVE, "bpm", startMs, endMs) },
                    u.points(MeasurementOrigin.BAND, "speed", startMs, endMs),
                    u.points(MeasurementOrigin.LIVE, "steps", startMs - 60_000, endMs + 60_000))
            }
        } catch (_: Exception) { return null }
        // step counter snapshots → validated increments; a smaller value starts a new epoch (day/device reset)
        var epoch = 0L; var last = -1L
        val samples = steps.sortedBy { it.first }.distinctBy { it.first }.mapNotNull { (t, v, _) ->
            val count = v.toLong().takeIf { v.isFinite() && it >= 0 } ?: return@mapNotNull null
            if (last >= 0 && count < last) epoch++
            last = count
            BandStepPatterns.CounterSample((t - startMs) / 1000.0, count, epoch)
        }
        val increments = try { BandStepPatterns.increments(samples) } catch (_: Exception) { emptyList() }
        val windows = ArrayList<SportFeatureExtractor.Window>()
        var s = 0.0
        while (s < duration && windows.size < SportFeatureExtractor.MAX_WINDOWS) {
            val e = minOf(duration, s + WINDOW_S)
            fun inWin(t: Long) = (t - startMs) / 1000.0 in s..<e
            val hrV = hr.filter { inWin(it.first) && it.second in 25.0..240.0 }.map { it.second }.takeIf { it.isNotEmpty() }?.average()
            val spV = speed.filter { inWin(it.first) && it.second in 0.0..40.0 }.map { it.second }.takeIf { it.isNotEmpty() }?.average()
            // only increments lying completely inside the window; none observed = missing, not zero
            val inc = increments.filter { it.startSeconds() >= s && it.endSeconds() <= e }
            val stepV = inc.takeIf { it.isNotEmpty() }?.sumOf { it.increment() }?.toDouble()
            if (hrV != null || spV != null || stepV != null)
                windows += SportFeatureExtractor.Window(s, e, spV, stepV, null, null, hrV, null, null, null, null)
            s = e
        }
        val fixes = points.sortedBy { it.timeMs }.filter { it.timeMs in startMs..endMs && it.accuracyMeters != null }
            .map { PhoneGpsContext.Fix((it.timeMs - startMs) / 1000.0, it.latitude, it.longitude, it.accuracyMeters!!.toDouble()) }
            .distinctBy { it.seconds() }
        return try { PhoneGpsContext.extract(duration, null, windows, fixes, PhoneGpsContext.Placement.UNKNOWN) } catch (_: Exception) { null }
    }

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

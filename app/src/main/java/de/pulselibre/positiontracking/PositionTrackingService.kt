package de.pulselibre.positiontracking

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import de.pulselibre.R

/**
 * Own `location` foreground service for the position track (#788); the CIRQA recording service stays connectedDevice.
 * Uses every Android provider that is available (GNSS, network, fused) and stores each fix with its own accuracy.
 */
class PositionTrackingService : Service() {
    private var thread: HandlerThread? = null
    private var store: PositionTrackStore? = null
    @Volatile private var sessionId: Long? = null
    /** #803/11: bumped on every stop; a provider registration queued before the stop checks it and does nothing. */
    @Volatile private var generation = 0
    private val listener = LocationListener { onLocation(it) }
    private var handler: Handler? = null
    private var writerLease: de.pulselibre.RestoreQuiescenceGate.WriterLease? = null
    /** Most accurate fix of the current 5-s window (owner 28.11.: one point, the most precise, every 5 s). */
    private var best: PositionPoint? = null
    private val flush = object : Runnable {
        override fun run() {
            val id = sessionId ?: return
            best?.let { try { store?.add(id, it) } catch (_: Exception) {} }
            best = null
            handler?.postDelayed(this, WINDOW_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (de.pulselibre.ExplicitAppExit.isRequested(this) || de.pulselibre.PendingRestoreRecovery.isRunning) {
            stopTracking()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> { stopTracking(); return START_NOT_STICKY }
            ACTION_START -> startTracking()
            else -> { stopSelf(); return START_NOT_STICKY }
        }
        return START_NOT_STICKY
    }

    private fun granted() = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // granted() is checked at the start of this function
    private fun startTracking() {
        if (de.pulselibre.ExplicitAppExit.isRequested(this)) { stopSelf(); return }
        if (sessionId != null) return
        if (de.pulselibre.RestoreQuiescenceGate.isExclusive()) { stopSelf(); return }
        if (!PositionTracking.isEnabled(this) || !granted()) { stopSelf(); return }
        writerLease = de.pulselibre.RestoreQuiescenceGate.beginWriter()
        if (writerLease == null) { stopSelf(); return }
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.pos_channel), NotificationManager.IMPORTANCE_LOW))
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(ID, notification())
        } catch (_: Exception) { writerLease?.release(); writerLease = null; stopSelf(); return }
        quiescent = false
        val db: PositionTrackStore
        val id: Long
        try {
            db = PositionTrackStore(this).also { store = it }
            db.closeDangling()
            id = db.startSession(System.currentTimeMillis(), null)
        } catch (_: Exception) {
            try { store?.close() } catch (_: Exception) {}
            store = null
            writerLease?.release(); writerLease = null
            quiescent = true
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        sessionId = id
        quiescent = false
        PositionTracking.setActive(this, id)
        val t = HandlerThread("position-track").also { it.start(); thread = it }
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val wanted = buildList {
            add(LocationManager.GPS_PROVIDER); add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= 31) add(LocationManager.FUSED_PROVIDER)
        }
        val h = Handler(t.looper).also { handler = it }
        h.postDelayed(flush, WINDOW_MS)
        val gen = generation
        running = true
        h.post {
            for (p in wanted) {
                if (gen != generation || sessionId == null) return@post
                try {
                    if (lm.allProviders.contains(p)) lm.requestLocationUpdates(p, INTERVAL_MS, 0f, listener, t.looper)
                } catch (_: SecurityException) {} catch (_: IllegalArgumentException) {}
            }
        }
    }

    /** Runs on the location HandlerThread (the converter must not run on the main thread). */
    @androidx.annotation.RequiresApi(34)
    @androidx.annotation.WorkerThread
    private fun addMsl(l: Location) {
        try { ((mslConverter as? android.location.altitude.AltitudeConverter) ?: android.location.altitude.AltitudeConverter().also { mslConverter = it }).addMslAltitudeToLocation(this, l) }
        catch (_: Exception) { } // model unavailable: keep the GPS height
    }
    private var mslConverter: Any? = null

    private fun onLocation(l: Location) {
        if (sessionId == null) return
        // #803/1: switching the option off ends the track at once, also when the app is closed
        if (!PositionTracking.isEnabled(this)) { android.os.Handler(mainLooper).post { stopTracking() }; return }
        // #809: on Android 14+ (S25) the height above sea level is computed on the phone from Android's bundled geoid
        // model when the provider did not deliver it; no network. Older Android (S10) keeps the GPS ellipsoid height.
        if (android.os.Build.VERSION.SDK_INT >= 34 && l.hasAltitude() && !l.hasMslAltitude()) addMsl(l)
        val point = PositionPoint(
            timeMs = l.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
            latitude = l.latitude, longitude = l.longitude,
            accuracyMeters = if (l.hasAccuracy()) l.accuracy else null,
            provider = l.provider,
            // #809: height above sea level where Android provides it (API 34+), else the GPS (ellipsoid) height
            altitudeMeters = if (android.os.Build.VERSION.SDK_INT >= 34 && l.hasMslAltitude()) l.mslAltitudeMeters
                else if (l.hasAltitude()) l.altitude else null,
            speedMps = if (l.hasSpeed()) l.speed else null,
            bearingDeg = if (l.hasBearing()) l.bearing else null
        )
        if (!point.isValid()) return
        best = PositionBest.pick(best, point)
    }

    /**
     * Idempotent. Main thread: no new registration may happen after this (generation), updates are removed at once
     * and again on the worker after any queued registration; the last point, the session end and the DB close run on
     * the worker in order, so no callback ever writes into a closed store (#803/11).
     */
    private fun stopTracking() {
        generation++
        running = false
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try { lm.removeUpdates(listener) } catch (_: Exception) {}
        val id = sessionId
        sessionId = null
        PositionTracking.setActive(this, null)
        val h = handler; val t = thread; val db = store
        handler = null; thread = null; store = null
        if (h != null) {
            h.removeCallbacks(flush)
            h.post {
                try { lm.removeUpdates(listener) } catch (_: Exception) {}
                val pending = best; best = null
                if (id != null) {
                    pending?.let { try { db?.add(id, it) } catch (_: Exception) {} }
                    try { db?.endSession(id, System.currentTimeMillis()) } catch (_: Exception) {}
                }
                try { db?.close() } catch (_: Exception) {}
                writerLease?.release(); writerLease = null
                quiescent = true
            }
            t?.quitSafely()
        } else {
            if (id != null) try { db?.endSession(id, System.currentTimeMillis()) } catch (_: Exception) {}
            try { db?.close() } catch (_: Exception) {}
            writerLease?.release(); writerLease = null
            quiescent = true
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (sessionId != null) stopTracking()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, PositionTrackingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle(getString(R.string.pos_notification_title))
            .setContentText(getString(R.string.pos_notification_text))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.pos_stop), stop).build())
            .build()
    }

    companion object {
        /** #803/2: true only while this process really runs a track; a persisted session id alone proves nothing. */
        @Volatile var running = false
            private set
        const val ACTION_START = "de.pulslibre.position.START"
        const val ACTION_STOP = "de.pulslibre.position.STOP"
        @Volatile var quiescent = true
            private set
        private const val CHANNEL = "position_track"
        private const val ID = 1788
        private const val INTERVAL_MS = 1_000L
        private const val WINDOW_MS = 5_000L
    }
}

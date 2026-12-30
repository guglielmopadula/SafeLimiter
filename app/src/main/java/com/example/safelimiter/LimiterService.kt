package com.example.safelimiter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import android.text.format.DateFormat
import java.util.Date
import java.util.Locale

class LimiterService : Service() {

    companion object {
        /** Ends the service completely. */
        const val ACTION_STOP = "com.example.safelimiter.STOP"
        /** Re-reads settings and per-output on/off state; starts the service if needed. */
        const val ACTION_REFRESH = "com.example.safelimiter.REFRESH"
        /** Turns the limiter on/off for one output (EXTRA_OUTPUT). The service keeps running. */
        const val ACTION_TOGGLE = "com.example.safelimiter.TOGGLE"
        const val EXTRA_OUTPUT = "output"
        /** Pauses limiting on every output for SUSPEND_MS, then resumes by itself. */
        const val ACTION_SUSPEND = "com.example.safelimiter.SUSPEND"
        /** Ends a pause early. */
        const val ACTION_RESUME = "com.example.safelimiter.RESUME"
        const val SUSPEND_MS = 3 * 60 * 1000L

        private const val CHANNEL = "limiter"
        private const val NOTIF_ID = 1
        private const val TAG = "SafeLimiter"
        private const val ROUTE_SETTLE_MS = 400L
    }

    private var dp: DynamicsProcessing? = null
    private val handler = Handler(Looper.getMainLooper())
    private var output: Output = Output.SPEAKER
    private var deviceCallbackRegistered = false

    private fun limiting() = Prefs.isEnabled(this, output) && !Prefs.isSuspended(this)

    // Ends a 3-minute pause automatically.
    private val resumeAfterPause = Runnable {
        Log.i(TAG, "Pause over, limiting again")
        Prefs.setSuspendedUntil(this, 0L)
        applySettings()
        updateNotification()
    }

    private fun scheduleResume() {
        handler.removeCallbacks(resumeAfterPause)
        val left = Prefs.suspendedUntil(this) - System.currentTimeMillis()
        if (left > 0) handler.postDelayed(resumeAfterPause, left)
        else if (Prefs.suspendedUntil(this) != 0L) Prefs.setSuspendedUntil(this, 0L) // expired while not running
    }

    // Re-attach if another app takes over the effect or the audio system restarts,
    // and catch any route change the device callback missed.
    private val watchdog = object : Runnable {
        override fun run() {
            checkRoute()
            // Backstop in case the timer was delayed (e.g. by deep sleep).
            if (Prefs.suspendedUntil(this@LimiterService) != 0L && !Prefs.isSuspended(this@LimiterService)) {
                resumeAfterPause.run()
            }
            if (limiting()) {
                val ok = try { dp?.let { it.hasControl() && it.enabled } ?: false } catch (t: Throwable) { false }
                if (!ok) attach()
            }
            handler.postDelayed(this, 5000)
        }
    }

    // Swap settings automatically when headphones / Bluetooth connect or disconnect.
    private val routeCheck = Runnable { checkRoute() }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = scheduleRouteCheck()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = scheduleRouteCheck()
    }

    private fun scheduleRouteCheck() {
        // Give Android a moment to finish rerouting before reading the new route.
        handler.removeCallbacks(routeCheck)
        handler.postDelayed(routeCheck, ROUTE_SETTLE_MS)
    }

    private fun checkRoute() {
        val now = OutputRoute.current(this)
        if (now != output) {
            Log.i(TAG, "Output changed: ${output.label} -> ${now.label}")
            output = now
            applySettings()
            updateNotification()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs.setRunning(this, false)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                val o = intent.getStringExtra(EXTRA_OUTPUT)
                    ?.let { k -> Output.values().firstOrNull { it.key == k } }
                    ?: OutputRoute.current(this)
                Prefs.setEnabled(this, o, !Prefs.isEnabled(this, o))
            }
            ACTION_SUSPEND -> Prefs.setSuspendedUntil(this, System.currentTimeMillis() + SUSPEND_MS)
            ACTION_RESUME -> Prefs.setSuspendedUntil(this, 0L)
            // ACTION_REFRESH, a plain start, or a system restart (null intent): fall through.
        }

        Prefs.setRunning(this, true)
        output = OutputRoute.current(this)
        scheduleResume()
        startInForeground()
        applySettings() // (re)applies settings / on-off state for the current output
        if (!deviceCallbackRegistered) {
            getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(deviceCallback, handler)
            deviceCallbackRegistered = true
        }
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, 5000)
        return START_STICKY
    }

    private fun buildLimiter(): DynamicsProcessing.Limiter {
        val s = Prefs.settings(this, output)
        return DynamicsProcessing.Limiter(
            true,          // inUse
            true,          // enabled
            0,             // linkGroup (both channels linked)
            s.attack,      // attack ms
            s.release,     // release ms
            s.ratio,       // ratio N:1
            s.threshold,   // threshold dBFS
            s.postGain     // post gain dB
        )
    }

    /**
     * Applies the current output's settings. If the limiter is stopped for this
     * output, the effect is removed but the service keeps running.
     */
    private fun applySettings() {
        if (!limiting()) {
            if (dp != null) Log.i(TAG, "Limiter off for ${output.label} (stopped or paused); passing audio through")
            release()
            return
        }
        val current = dp
        val ok = try { current != null && current.hasControl() } catch (_: Throwable) { false }
        if (ok) {
            try {
                current!!.setLimiterAllChannelsTo(buildLimiter())
                current.enabled = true
                Log.i(TAG, "Applied ${output.label} settings")
                return
            } catch (t: Throwable) {
                Log.w(TAG, "In-place update failed, re-attaching", t)
            }
        }
        attach()
    }

    private fun attach() {
        release()
        try {
            val limiter = buildLimiter()
            val cfg = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,            // channels
                false, 0,     // pre-EQ
                false, 0,     // multiband compressor
                false, 0,     // post-EQ
                true          // limiter
            ).setLimiterAllChannelsTo(limiter).build()

            dp = DynamicsProcessing(Int.MAX_VALUE, 0, cfg).apply {
                setLimiterAllChannelsTo(limiter)
                enabled = true
            }
            Log.i(TAG, "Attached (${output.label}), control=${dp?.hasControl()}")
        } catch (t: Throwable) {
            Log.e(TAG, "Attach failed", t)
            dp = null
        }
    }

    private fun release() {
        try { dp?.enabled = false; dp?.release() } catch (_: Throwable) {}
        dp = null
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val togglePi = PendingIntent.getService(
            this, 2,
            Intent(this, LimiterService::class.java)
                .setAction(ACTION_TOGGLE)
                .putExtra(EXTRA_OUTPUT, output.key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopAllPi = PendingIntent.getService(
            this, 1, Intent(this, LimiterService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)

        if (Prefs.isSuspended(this)) {
            val until = Prefs.suspendedUntil(this)
            val resumePi = PendingIntent.getService(
                this, 3, Intent(this, LimiterService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_IMMUTABLE
            )
            b.setContentTitle("Limiter paused on all outputs")
                .setContentText("Turns back on at " + DateFormat.getTimeFormat(this).format(Date(until)))
                .setWhen(until)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
                .addAction(0, "Resume now", resumePi)
        } else {
            val on = limiting()
            b.setContentTitle(if (on) "Limiter on · ${output.label}" else "Limiter stopped for ${output.label}")
                .setContentText(
                    if (on) String.format(Locale.US, "Ceiling %.1f dBFS", Prefs.settings(this, output).ceiling)
                    else "Still running, and ready for the other outputs"
                )
                .setShowWhen(false)
                .addAction(0, if (on) "Stop ${output.label}" else "Start ${output.label}", togglePi)
        }
        return b.addAction(0, "Stop all", stopAllPi).build()
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification())
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Limiter", NotificationManager.IMPORTANCE_LOW)
        )
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(routeCheck)
        handler.removeCallbacks(resumeAfterPause)
        if (deviceCallbackRegistered) {
            try { getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Throwable) {}
            deviceCallbackRegistered = false
        }
        release()
        super.onDestroy()
    }
}

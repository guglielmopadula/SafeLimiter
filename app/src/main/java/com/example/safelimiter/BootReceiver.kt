package com.example.safelimiter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Restarts the limiter after a reboot, but only if it was running before. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Prefs.isRunning(context)) return
        try {
            context.startForegroundService(Intent(context, LimiterService::class.java))
        } catch (t: Throwable) {
            Log.e("SafeLimiter", "Could not start limiter on boot", t)
        }
    }
}

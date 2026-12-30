package com.example.safelimiter

import android.content.Context
import android.content.SharedPreferences

/**
 * Stored limiter settings, one set per output (Bluetooth, wired, speaker).
 * Settings saved by version 1.x (a single set) are used as the starting
 * values for every output, so nothing is lost on upgrade.
 */
object Prefs {
    private const val FILE = "limiter_prefs"
    private const val K_RUNNING = "running"
    private const val K_SUSPENDED_UNTIL = "suspended_until"

    data class Settings(
        val threshold: Float,
        val postGain: Float,
        val ratio: Float,
        val attack: Float,
        val release: Float
    ) {
        val ceiling get() = threshold + postGain
    }

    private val DEFAULTS = mapOf(
        "threshold" to -30f,
        "post_gain" to -29f,
        "ratio" to 20f,
        "attack" to 1f,
        "release" to 200f
    )

    private fun sp(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun get(c: Context, out: Output, name: String): Float {
        val p = sp(c)
        val legacy = p.getFloat(name, DEFAULTS.getValue(name))   // single-set value from v1.x
        return p.getFloat("${out.key}_$name", legacy)
    }

    fun settings(c: Context, out: Output) = Settings(
        threshold = get(c, out, "threshold"),
        postGain = get(c, out, "post_gain"),
        ratio = get(c, out, "ratio"),
        attack = get(c, out, "attack"),
        release = get(c, out, "release")
    )

    fun save(c: Context, out: Output, s: Settings) {
        sp(c).edit()
            .putFloat("${out.key}_threshold", s.threshold)
            .putFloat("${out.key}_post_gain", s.postGain)
            .putFloat("${out.key}_ratio", s.ratio)
            .putFloat("${out.key}_attack", s.attack)
            .putFloat("${out.key}_release", s.release)
            .apply()
    }

    fun isRunning(c: Context) = sp(c).getBoolean(K_RUNNING, false)
    fun setRunning(c: Context, running: Boolean) =
        sp(c).edit().putBoolean(K_RUNNING, running).apply()

    /** Whether the limiter is on for this output. Off = the service keeps running but passes audio through. */
    fun isEnabled(c: Context, out: Output) = sp(c).getBoolean("${out.key}_enabled", true)
    fun setEnabled(c: Context, out: Output, enabled: Boolean) =
        sp(c).edit().putBoolean("${out.key}_enabled", enabled).apply()

    /** Wall-clock time (ms) until which limiting is paused on every output; 0 = not paused. */
    fun suspendedUntil(c: Context) = sp(c).getLong(K_SUSPENDED_UNTIL, 0L)
    fun setSuspendedUntil(c: Context, until: Long) =
        sp(c).edit().putLong(K_SUSPENDED_UNTIL, until).apply()
    fun isSuspended(c: Context) = System.currentTimeMillis() < suspendedUntil(c)

    fun isStateKey(key: String?) =
        key == K_RUNNING || key == K_SUSPENDED_UNTIL || key?.endsWith("_enabled") == true

    fun listen(c: Context, l: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp(c).registerOnSharedPreferenceChangeListener(l)
    fun unlisten(c: Context, l: SharedPreferences.OnSharedPreferenceChangeListener) =
        sp(c).unregisterOnSharedPreferenceChangeListener(l)
}

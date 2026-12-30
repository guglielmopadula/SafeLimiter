package com.example.safelimiter

import android.Manifest
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.format.DateFormat
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MIN_DB = -90f
        private const val MAX_DB = 0f
        private const val MENU_PAUSE = 1
        private const val MENU_RESUME = 2
        private const val MENU_START_ALL = 3
        private const val MENU_STOP_ALL = 4
    }

    private class OutputRow(val container: View, val label: TextView, val status: TextView, val button: Button)

    private lateinit var root: LinearLayout
    private lateinit var activeText: TextView
    private lateinit var serviceText: TextView
    private val rows = mutableMapOf<Output, OutputRow>()
    private lateinit var tabs: RadioGroup
    private val tabButtons = mutableMapOf<Output, RadioButton>()
    private lateinit var ce: EditText
    private lateinit var slider: SeekBar
    private lateinit var th: EditText
    private lateinit var pg: EditText
    private lateinit var ra: EditText
    private lateinit var at: EditText
    private lateinit var re: EditText
    private lateinit var note: TextView
    private lateinit var applyBtn: Button

    /** The output whose settings are being edited. */
    private var selected = Output.SPEAKER
    /** The output audio is playing through right now. */
    private var active = Output.SPEAKER

    // Keeps the ceiling, threshold and post gain in step without feedback loops.
    private var syncing = false
    // The threshold the user last chose. Ceiling edits split against this, so
    // half-typed values (e.g. "-5" on the way to "-59") don't move it for good.
    private var baseThreshold = -30f

    private val handler = Handler(Looper.getMainLooper())
    private val refreshActive = Runnable { updateActive() }
    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = scheduleRefresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = scheduleRefresh()
    }

    // Keeps the on/off rows and menu in step when the notification buttons
    // or the end of a pause change the state.
    private val stateListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (Prefs.isStateKey(key)) handler.post { refreshState() }
    }

    private fun scheduleRefresh() {
        handler.removeCallbacks(refreshActive)
        handler.postDelayed(refreshActive, 400)
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.1f", v)
    private fun num(e: EditText, def: Float) =
        e.text.toString().replace(',', '.').toFloatOrNull() ?: def

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val dp = resources.displayMetrics.density
            // Extra room at the top so the first line sits clear of the action bar.
            setPadding((16 * dp).toInt(), (32 * dp).toInt(), (16 * dp).toInt(), (24 * dp).toInt())
        }

        // --- Status -------------------------------------------------------------
        activeText = TextView(this).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        }
        root.addView(activeText)
        serviceText = TextView(this).apply { setPadding(0, 4, 0, 16) }
        root.addView(serviceText)

        // --- Settings editor ------------------------------------------------------
        root.addView(sectionTitle("Edit settings for"))
        tabs = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        for (o in Output.values()) {
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = o.label
                setPadding(0, 0, 24, 0)
            }
            tabButtons[o] = rb
            tabs.addView(rb)
        }
        tabs.setOnCheckedChangeListener { _, id ->
            tabButtons.entries.firstOrNull { it.value.id == id }?.key?.let { loadProfile(it) }
        }
        root.addView(tabs)

        root.addView(TextView(this).apply {
            text = "Ceiling (dBFS) — maximum output level"
            textSize = 18f
            setPadding(0, 24, 0, 0)
        })
        ce = numberField().apply { textSize = 18f }
        root.addView(ce)
        slider = SeekBar(this).apply { max = (MAX_DB - MIN_DB).toInt() } // 1 dB steps
        root.addView(slider)

        th = labeledField("Threshold (dBFS)")
        pg = labeledField("Post gain (dB)")
        ra = labeledField("Ratio (N:1)")
        at = labeledField("Attack (ms)")
        re = labeledField("Release (ms)")

        note = TextView(this).apply { setPadding(0, 16, 0, 16) }
        root.addView(note)

        watch(ce) { ce.text.toString().replace(',', '.').toFloatOrNull()?.let { onCeilingChanged(it, false) } }
        watch(th) { onDetailChanged() }
        watch(pg) { onDetailChanged() }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) onCeilingChanged(MIN_DB + p, true)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        applyBtn = Button(this).apply { setOnClickListener { saveSettings() } }
        root.addView(applyBtn)

        // --- One Stop/Start button per output (bottom of the screen) -------------
        root.addView(sectionTitle("Limiter on this output").apply { setPadding(0, 40, 0, 8) })
        for (o in Output.values()) addOutputRow(o)

        setContentView(ScrollView(this).apply { addView(root) })

        // Start on the output that's playing now.
        active = OutputRoute.current(this)
        tabs.check(tabButtons.getValue(active).id)   // triggers loadProfile
        updateActive()
    }

    override fun onResume() {
        super.onResume()
        getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(deviceCallback, handler)
        Prefs.listen(this, stateListener)
        updateActive()
    }

    override fun onPause() {
        getSystemService(AudioManager::class.java)?.unregisterAudioDeviceCallback(deviceCallback)
        Prefs.unlisten(this, stateListener)
        handler.removeCallbacks(refreshActive)
        super.onPause()
    }

    // --- ⋮ menu: pause for 3 minutes, and full start/stop --------------------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_PAUSE, 0, "Pause for 3 minutes")
        menu.add(Menu.NONE, MENU_RESUME, 1, "Resume now")
        menu.add(Menu.NONE, MENU_START_ALL, 2, "Start limiter")
        menu.add(Menu.NONE, MENU_STOP_ALL, 3, "Stop limiter completely")
        for (i in 0 until menu.size()) menu.getItem(i).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val running = Prefs.isRunning(this)
        val paused = running && Prefs.isSuspended(this)
        menu.findItem(MENU_PAUSE)?.isVisible = running && !paused
        menu.findItem(MENU_RESUME)?.isVisible = paused
        menu.findItem(MENU_START_ALL)?.isVisible = !running
        menu.findItem(MENU_STOP_ALL)?.isVisible = running
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            MENU_PAUSE -> {
                sendToService(LimiterService.ACTION_SUSPEND)
                Toast.makeText(this, "Limiter paused for 3 minutes on all outputs", Toast.LENGTH_SHORT).show()
            }
            MENU_RESUME -> {
                sendToService(LimiterService.ACTION_RESUME)
                Toast.makeText(this, "Limiter resumed", Toast.LENGTH_SHORT).show()
            }
            MENU_START_ALL -> sendToService(LimiterService.ACTION_REFRESH)
            MENU_STOP_ALL -> {
                startService(Intent(this, LimiterService::class.java).setAction(LimiterService.ACTION_STOP))
                Toast.makeText(this, "Limiter stopped completely", Toast.LENGTH_SHORT).show()
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    // --- UI helpers -------------------------------------------------------------

    private fun sectionTitle(t: String) = TextView(this).apply {
        text = t
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 8, 0, 8)
    }

    private fun addOutputRow(o: Output) {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val label = TextView(this).apply { textSize = 16f }
        val status = TextView(this).apply { setPadding(16, 0, 16, 0) }
        val button = Button(this).apply { setOnClickListener { toggleOutput(o) } }
        row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(status)
        row.addView(button)
        root.addView(row)
        rows[o] = OutputRow(row, label, status, button)
    }

    private fun numberField() = EditText(this).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
    }

    private fun labeledField(label: String): EditText {
        root.addView(TextView(this).apply { text = label })
        return numberField().also { root.addView(it) }
    }

    private fun watch(e: EditText, block: () -> Unit) = e.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(s: Editable?) = block()
    })

    private fun setSlider(ceiling: Float) {
        slider.progress = (ceiling.coerceIn(MIN_DB, MAX_DB) - MIN_DB).roundToInt()
    }

    private fun updateActive() {
        active = OutputRoute.current(this)
        activeText.text = "Now playing through: ${active.label}"
        for ((o, rb) in tabButtons) rb.text = if (o == active) "${o.label} •" else o.label
        refreshState()
    }

    /** Updates the service line, the per-output rows and the ⋮ menu. */
    private fun refreshState() {
        val running = Prefs.isRunning(this)
        val paused = running && Prefs.isSuspended(this)
        serviceText.text = when {
            !running -> "Service: stopped. Use Start on an output, or ⋮ → Start limiter."
            paused -> "Service: running · paused on all outputs until " +
                    DateFormat.getTimeFormat(this).format(Date(Prefs.suspendedUntil(this)))
            else -> "Service: running"
        }
        for ((o, r) in rows) {
            // Only the output picked in the tabs is shown.
            r.container.visibility = if (o == selected) View.VISIBLE else View.GONE
            val on = Prefs.isEnabled(this, o)
            r.label.text = if (o == active) "${o.label} •" else o.label
            r.status.text = when {
                !running -> "Off"
                !on -> "Stopped"
                paused -> "Paused"
                else -> "Limiting"
            }
            r.button.text = if (on) "Stop" else "Start"
        }
        invalidateOptionsMenu()
    }

    // --- Actions ------------------------------------------------------------------

    /** Sends a command to the service, starting it if it isn't running. */
    private fun sendToService(action: String) {
        startForegroundService(Intent(this, LimiterService::class.java).setAction(action))
    }

    private fun toggleOutput(o: Output) {
        val turnOn = !Prefs.isEnabled(this, o)
        Prefs.setEnabled(this, o, turnOn)
        // Stopping one output never ends the service. Starting one starts the service if needed.
        if (Prefs.isRunning(this) || turnOn) sendToService(LimiterService.ACTION_REFRESH)
        refreshState()
    }

    // --- Settings logic ----------------------------------------------------------

    /** Works out threshold and post gain for a ceiling. Post gain never goes above 0 dB. */
    private fun splitCeiling(ceiling: Float, threshold: Float): Pair<Float, Float> {
        val c = ceiling.coerceIn(MIN_DB, MAX_DB)
        val t = threshold.coerceIn(MIN_DB, MAX_DB)
        return if (c > t) Pair(c, 0f)              // ceiling above threshold: raise threshold, no boost
        else Pair(t, (c - t).coerceAtLeast(MIN_DB))
    }

    private fun showSettings(s: Prefs.Settings) {
        syncing = true
        th.setText(fmt(s.threshold))
        pg.setText(fmt(s.postGain))
        ra.setText(fmt(s.ratio))
        at.setText(fmt(s.attack))
        re.setText(fmt(s.release))
        ce.setText(fmt(s.ceiling))
        setSlider(s.ceiling)
        syncing = false
        baseThreshold = s.threshold
    }

    private fun loadProfile(o: Output) {
        selected = o
        showSettings(Prefs.settings(this, o))
        note.text = ""
        applyBtn.text = "Save ${o.label} settings"
        refreshState()
    }

    private fun onCeilingChanged(ceiling: Float, fromSlider: Boolean) {
        if (syncing) return
        syncing = true
        val (t, g) = splitCeiling(ceiling, baseThreshold)
        th.setText(fmt(t))
        pg.setText(fmt(g))
        if (fromSlider) ce.setText(fmt(ceiling)) else setSlider(ceiling)
        note.text = if (ceiling > MAX_DB || ceiling < MIN_DB)
            "Ceiling must be between ${MIN_DB.toInt()} and ${MAX_DB.toInt()} dBFS." else ""
        syncing = false
    }

    private fun onDetailChanged() {
        if (syncing) return
        syncing = true
        baseThreshold = num(th, -30f)
        val c = num(th, -30f) + num(pg, -29f)
        ce.setText(fmt(c))
        setSlider(c)
        note.text = ""
        syncing = false
    }

    /** Reads the form, with the same limits as before (post gain never boosts). */
    private fun readForm(): Prefs.Settings {
        val (t, g) = splitCeiling(num(ce, -59f), baseThreshold)
        return Prefs.Settings(
            threshold = t,
            postGain = g.coerceIn(MIN_DB, 0f),
            ratio = num(ra, 20f).coerceAtLeast(1f),
            attack = num(at, 1f).coerceAtLeast(0.1f),
            release = num(re, 200f).coerceAtLeast(1f)
        )
    }

    private fun saveSettings() {
        val s = readForm()
        Prefs.save(this, selected, s)
        showSettings(s)
        note.text = ""
        sendToService(LimiterService.ACTION_REFRESH)   // starts the service if it isn't running
        val extra = when {
            !Prefs.isEnabled(this, selected) -> " (${selected.label} is stopped; tap Start to use it)"
            selected != active -> " (used when audio plays through ${selected.label})"
            else -> ""
        }
        Toast.makeText(this, "${selected.label} ceiling set to ${fmt(s.ceiling)} dBFS$extra", Toast.LENGTH_LONG).show()
    }
}

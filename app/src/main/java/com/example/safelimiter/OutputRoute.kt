package com.example.safelimiter

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/** The three outputs that each get their own limiter settings. */
enum class Output(val key: String, val label: String) {
    BLUETOOTH("bt", "Bluetooth"),
    WIRED("wired", "Wired"),
    SPEAKER("speaker", "Speaker");
}

/** Works out which output media audio is playing through right now. */
object OutputRoute {

    private val BLUETOOTH_TYPES = setOf(
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST
    )

    private val WIRED_TYPES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_HDMI_EARC
    )

    private val SPEAKER_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE,
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
    )

    private fun classify(type: Int): Output? = when (type) {
        in BLUETOOTH_TYPES -> Output.BLUETOOTH
        in WIRED_TYPES -> Output.WIRED
        in SPEAKER_TYPES -> Output.SPEAKER
        else -> null
    }

    fun current(context: Context): Output {
        val am = context.getSystemService(AudioManager::class.java) ?: return Output.SPEAKER

        // Android 13+: ask the system where media audio is actually routed.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                am.getAudioDevicesForAttributes(attrs)
                    .firstNotNullOfOrNull { classify(it.type) }
                    ?.let { return it }
            } catch (_: Throwable) { /* fall through */ }
        }

        // Older Android: use the same priority Android uses for media
        // (Bluetooth over wired over the built-in speaker).
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).mapNotNull { classify(it.type) }
        return when {
            Output.BLUETOOTH in outputs -> Output.BLUETOOTH
            Output.WIRED in outputs -> Output.WIRED
            else -> Output.SPEAKER
        }
    }
}

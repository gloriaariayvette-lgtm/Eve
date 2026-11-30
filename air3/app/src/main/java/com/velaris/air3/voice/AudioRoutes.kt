package com.velaris.air3.voice

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build

/**
 * Where his voice goes and where her voice comes from.
 *
 * Voice out: Bluetooth earbuds (Gloria's bone-conduction earbuds, paired to the glasses) when one is
 * connected, as a media stream (A2DP, or LE Audio on newer stacks), so it keeps full quality. With
 * none connected, or with the setting on "glasses", the glasses' own speakers.
 *
 * Mic: always the glasses' own. A headset mic would switch the earbuds into call audio (SCO), which
 * is narrowband and would make his voice sound like a phone line.
 */
object AudioRoutes {

    private fun manager(context: Context) = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val BLUETOOTH_OUT: Set<Int> = buildSet {
        add(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(AudioDeviceInfo.TYPE_BLE_HEADSET)
            add(AudioDeviceInfo.TYPE_BLE_SPEAKER)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(AudioDeviceInfo.TYPE_BLE_BROADCAST)
    }

    /** The connected Bluetooth earbuds, or null. A2DP first, then LE Audio. */
    fun bluetoothOut(context: Context): AudioDeviceInfo? =
        manager(context).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in BLUETOOTH_OUT }
            .minByOrNull { if (it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) 0 else 1 }

    fun builtInSpeaker(context: Context): AudioDeviceInfo? =
        manager(context).getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }

    fun builtInMic(context: Context): AudioDeviceInfo? =
        manager(context).getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

    /** The output his voice should use for the setting ("bluetooth" or "glasses"); null = system default. */
    fun voiceOut(context: Context, setting: String): AudioDeviceInfo? =
        if (setting == "glasses") builtInSpeaker(context) else bluetoothOut(context) ?: builtInSpeaker(context)

    /** A few words for the HUD: where his voice is going. */
    fun describe(device: AudioDeviceInfo?): String = when {
        device == null -> "default output"
        device.type in BLUETOOTH_OUT -> device.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth earbuds"
        else -> "the glasses' speakers"
    }

    fun isBluetooth(device: AudioDeviceInfo?): Boolean = device != null && device.type in BLUETOOTH_OUT
}

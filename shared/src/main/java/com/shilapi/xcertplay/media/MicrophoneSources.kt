package com.shilapi.xcertplay.media

import android.media.MediaRecorder
import android.os.Build

/**
 * The microphone input source preference and the per-device candidate order.
 *
 * Ported from the reference (EasyPlay) `LegacyMicrophoneSources`: the reference's own notes say the
 * automatic choice on the CS11 (API 19, Freescale, model CS11) and on the E03 is the plain `MIC`
 * source, while every other device tries `VOICE_RECOGNITION` first and `MIC` second. A user-chosen
 * source is put in front of the automatic list. [com.shilapi.xcertplay.media.MicrophoneUplink] adds
 * its own fallback ladder after these candidates, so a source that cannot be opened still falls
 * through instead of leaving CarPlay without a microphone.
 *
 * Values are the platform `MediaRecorder.AudioSource` constants, which exist on API 19.
 */
object MicrophoneSources {
    /** "Automatic (keep the device's own adaptation)". */
    const val AUTO = 0

    /** The selectable values, in the order the settings dialog lists them. */
    val SUPPORTED: List<Int> = listOf(
        AUTO,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
    )

    /** True on the CS11 head unit (API 19, Freescale CS11) — the device the reference adapted by hand. */
    fun isCs11Device(
        sdk: Int = Build.VERSION.SDK_INT,
        manufacturer: String = Build.MANUFACTURER,
        model: String = Build.MODEL,
    ): Boolean = sdk == 19 && manufacturer.equals("Freescale", ignoreCase = true) &&
        model.equals("CS11", ignoreCase = true)

    /** Unknown values fall back to [AUTO] instead of failing the session. */
    fun sanitize(source: Int): Int = if (source in SUPPORTED) source else AUTO

    /**
     * The automatic candidates for a device: the reference's rule, kept verbatim.
     *
     * CS11 (API 19, Freescale, CS11) and E03: `MIC` only. Everything else: `VOICE_RECOGNITION`, `MIC`.
     */
    fun automatic(
        sdk: Int = Build.VERSION.SDK_INT,
        device: String = Build.DEVICE,
        manufacturer: String = Build.MANUFACTURER,
        model: String = Build.MODEL,
    ): List<Int> {
        val verifiedCs11 = sdk == 19 && manufacturer.equals("Freescale", ignoreCase = true) &&
            model.equals("CS11", ignoreCase = true)
        val e03 = sdk >= 29 && device.startsWith("e03", ignoreCase = true)
        return if (verifiedCs11 || e03) {
            listOf(MediaRecorder.AudioSource.MIC)
        } else {
            listOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        }
    }

    /** [preferredSource] first (when not [AUTO]), then [automatic], without duplicates. */
    fun candidates(
        preferredSource: Int,
        sdk: Int = Build.VERSION.SDK_INT,
        device: String = Build.DEVICE,
        manufacturer: String = Build.MANUFACTURER,
        model: String = Build.MODEL,
    ): List<Int> {
        val preferred = sanitize(preferredSource)
        val automatic = automatic(sdk, device, manufacturer, model)
        return if (preferred == AUTO) automatic else (listOf(preferred) + automatic).distinct()
    }
}

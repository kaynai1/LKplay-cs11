package com.shilapi.xcertplay.media

/**
 * Linear gain applied to the microphone's 16-bit PCM before it is encoded, ported from the
 * reference (EasyPlay) `LegacyMicrophoneGain` / `LegacyMicrophoneSettings`.
 *
 * The car's microphone often reaches the phone too quietly; the reference offers 80%–200% in 10%
 * steps with 100% as the default. Samples are saturated to the 16-bit range instead of wrapping.
 */
object MicrophoneGain {
    const val MIN_PERCENT = 80
    const val MAX_PERCENT = 200
    const val DEFAULT_PERCENT = 100
    const val STEP_PERCENT = 10

    fun sanitize(percent: Int): Int = percent.coerceIn(MIN_PERCENT, MAX_PERCENT)

    /**
     * Scales little-endian 16-bit PCM in place and returns the peak absolute sample (0..32768).
     *
     * At 100% the buffer is left untouched and the peak is still measured, so the level diagnostic
     * keeps working with the default setting.
     */
    fun applyPcm16InPlace(buffer: ByteArray, count: Int = buffer.size, percent: Int): Int {
        require(count in 0..buffer.size) { "count out of range: $count" }
        val gain = sanitize(percent)
        var peak = 0
        var offset = 0
        while (offset + 1 < count) {
            val low = buffer[offset].toInt() and 0xFF
            val high = buffer[offset + 1].toInt()
            val sample = ((high shl 8) or low).toShort().toInt()
            val amplified = if (gain == 100) sample else ((sample * gain) / 100).coerceIn(-32768, 32767)
            if (gain != 100) {
                buffer[offset] = (amplified and 0xFF).toByte()
                buffer[offset + 1] = ((amplified shr 8) and 0xFF).toByte()
            }
            val magnitude = if (amplified < 0) -amplified else amplified
            if (magnitude > peak) peak = magnitude
            offset += 2
        }
        return peak
    }

    /** The peak as a percentage of full scale, as the reference reports it. */
    fun peakPercent(peak: Int): Int = (peak.coerceIn(0, 32768) * 100) / 32768
}

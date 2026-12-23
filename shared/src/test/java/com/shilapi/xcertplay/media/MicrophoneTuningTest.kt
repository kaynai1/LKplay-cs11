package com.shilapi.xcertplay.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MicrophoneTuningTest {
    @Test fun cs11AutomaticCandidatesAreMicOnly() {
        assertEquals(
            listOf(1),
            MicrophoneSources.automatic(sdk = 19, device = "cs11", manufacturer = "Freescale", model = "CS11"),
        )
    }

    @Test fun e03AutomaticCandidatesAreMicOnly() {
        assertEquals(
            listOf(1),
            MicrophoneSources.automatic(sdk = 29, device = "e03_head", manufacturer = "Ecarx", model = "E03"),
        )
    }

    @Test fun otherDevicesTryVoiceRecognitionThenMic() {
        assertEquals(
            listOf(6, 1),
            MicrophoneSources.automatic(sdk = 28, device = "generic", manufacturer = "Google", model = "Pixel"),
        )
    }

    @Test fun preferredSourceGoesFirstWithoutDuplicates() {
        assertEquals(
            listOf(7, 1),
            MicrophoneSources.candidates(
                preferredSource = 7,
                sdk = 19,
                device = "cs11",
                manufacturer = "Freescale",
                model = "CS11",
            ),
        )
        assertEquals(
            listOf(1),
            MicrophoneSources.candidates(
                preferredSource = 1,
                sdk = 19,
                device = "cs11",
                manufacturer = "Freescale",
                model = "CS11",
            ),
        )
    }

    @Test fun unsupportedPreferredSourceFallsBackToAutomatic() {
        assertEquals(
            listOf(1),
            MicrophoneSources.candidates(
                preferredSource = 4,
                sdk = 19,
                device = "cs11",
                manufacturer = "Freescale",
                model = "CS11",
            ),
        )
        assertEquals(0, MicrophoneSources.sanitize(-1))
    }

    @Test fun gainIsClampedToItsRange() {
        assertEquals(80, MicrophoneGain.sanitize(10))
        assertEquals(200, MicrophoneGain.sanitize(500))
        assertEquals(100, MicrophoneGain.sanitize(100))
    }

    @Test fun applyGainScalesSamplesAndSaturates() {
        // Two samples: 1000 (0x03E8) and -32768 (0x8000), scaled by 150% -> 1500 and -32768 (saturated).
        val buffer = byteArrayOf(0xE8.toByte(), 0x03, 0x00, 0x80.toByte())
        val peak = MicrophoneGain.applyPcm16InPlace(buffer, buffer.size, 150)
        assertEquals(32768, peak)
        assertArrayEquals(byteArrayOf(0xDC.toByte(), 0x05, 0x00, 0x80.toByte()), buffer)
    }

    @Test fun defaultGainLeavesBufferUntouchedAndStillMeasuresPeak() {
        val before = byteArrayOf(0xE8.toByte(), 0x03, 0x18.toByte(), 0xFC.toByte())
        val copy = before.copyOf()
        val peak = MicrophoneGain.applyPcm16InPlace(before, before.size, 100)
        assertArrayEquals(copy, before)
        assertEquals(1000, peak)
    }

    @Test fun peakPercentMatchesReferenceFormula() {
        assertEquals(100, MicrophoneGain.peakPercent(32768))
        assertEquals(50, MicrophoneGain.peakPercent(16384))
        assertEquals(0, MicrophoneGain.peakPercent(-5))
    }
}

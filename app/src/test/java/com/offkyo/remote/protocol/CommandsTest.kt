package com.offkyo.remote.protocol

import com.offkyo.remote.testing.Captures
import org.junit.Assert.assertEquals
import org.junit.Test

/** Exact command strings, checked against the TX-NR525's real profile ranges. */
class CommandsTest {
    private val profile = ReceiverProfile.parse(Captures.messages(Captures.sessionStandby).first { it.cmd == "NRI" }.param)!!
    private val bass = profile.control("Bass")
    private val center = profile.control("Center Level")
    private val sub = profile.control("Subwoofer Level")

    @Test fun powerMuteAndToggles() {
        assertEquals("PWR01", Commands.power(true))
        assertEquals("PWR00", Commands.power(false))
        assertEquals("AMT01", Commands.toggleMute(false))
        assertEquals("AMT00", Commands.toggleMute(true))
        assertEquals("AMT01", Commands.toggleMute(null)) // unknown: mute
        assertEquals("PMB01", Commands.phaseMatchingBass(true))
        assertEquals("MOT00", Commands.musicOptimizer(false))
    }

    @Test fun volumeIsTwoDigitUppercaseHexClampedToTheProfile() {
        val max = profile.mainVolumeMax // 80 on the TX-NR525
        assertEquals("MVL00", Commands.volume(0, max))
        assertEquals("MVL1C", Commands.volume(28, max))
        assertEquals("MVL50", Commands.volume(80, max))
        assertEquals("MVL50", Commands.volume(81, max)) // never above volmax
        assertEquals("MVL00", Commands.volume(-3, max))
        assertEquals("MVLC8", Commands.volume(200, 200)) // 0.5 dB-step models
    }

    @Test fun inputAndModeIdsAreNormalised() {
        assertEquals("SLI10", Commands.input("10"))
        assertEquals("SLI2B", Commands.input("2b")) // NRI ids are lowercase on this unit
        assertEquals("SLI05", Commands.input("5"))
        assertEquals("LMD0D", Commands.listeningMode("0d"))
        assertEquals("LMD80", Commands.listeningMode("80"))
    }

    @Test fun toneAndLevelsUseSignedHexWithinTheReceiversRanges() {
        assertEquals("TFRB+4", Commands.bass(4, bass))
        assertEquals("TFRB00", Commands.bass(0, bass))
        assertEquals("TFRB-A", Commands.bass(-10, bass))
        assertEquals("TFRB+A", Commands.bass(14, bass)) // clamped to max 10
        assertEquals("TFRT-2", Commands.treble(-2, profile.control("Treble")))
        assertEquals("CTL+C", Commands.center(12, center))
        assertEquals("CTL-C", Commands.center(-20, center))
        assertEquals("SWL-F", Commands.subwoofer(-15, sub))
        assertEquals("SWL+C", Commands.subwoofer(15, sub)) // sub max is +12
    }

    @Test fun levelsFallBackToDefaultRangesWithoutAProfileControl() {
        assertEquals("TFRB+A", Commands.bass(99, null))
        assertEquals("SWL-F", Commands.subwoofer(-99, null))
        // A profile can't push the 1-digit format beyond ±15.
        assertEquals("CTL+F", Commands.center(40, Control("Center Level", true, -40, 40, 1)))
    }
}

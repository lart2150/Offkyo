package com.offkyo.remote.protocol

import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.data.apply
import com.offkyo.remote.testing.Captures
import com.offkyo.remote.testing.receiverPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Branches the happy-path tests don't reach: malformed input and unusual replies. */
class EdgeCaseTest {
    private fun msg(s: String) = IscpMessage(s.take(3), s.drop(3))

    // ---- framing ------------------------------------------------------------------------

    @Test fun payloadsTooShortOrWithoutBangAreIgnored() {
        assertNull(Iscp.parsePayload("!1PW".toByteArray()))
        assertNull(Iscp.parsePayload("1PWR01".toByteArray()))
        assertEquals("PWR01", Iscp.parsePayload("!1PWR01\r\n".toByteArray()).toString())
    }

    @Test fun framerResyncsAfterJunkAndWaitsForPartialPackets() {
        val f = IscpFramer()
        val pkt = receiverPacket("MVL28")
        val junk = "xxISCxISCP".toByteArray() // contains a false "ISCP" start
        assertTrue(f.feed(junk, junk.size).isEmpty())
        val firstHalf = pkt.copyOfRange(0, 10)
        assertTrue(f.feed(firstHalf, firstHalf.size).isEmpty())
        val rest = pkt.copyOfRange(10, pkt.size)
        assertEquals(listOf("MVL28"), f.feed(rest, rest.size).map { it.toString() })
    }

    @Test fun framerSkipsNegativeOrHugeDataSizes() {
        val bad = "ISCP".toByteArray() + java.nio.ByteBuffer.allocate(12).putInt(16).putInt(-5).put(1).array()
        val huge = "ISCP".toByteArray() + java.nio.ByteBuffer.allocate(12).putInt(16).putInt(5 shl 20).put(1).array()
        val stream = bad + huge + receiverPacket("AMT01")
        assertEquals(listOf("AMT01"), IscpFramer().feed(stream, stream.size).map { it.toString() })
    }

    private fun header(dataSize: Int, version: Int = 1) =
        "ISCP".toByteArray() + java.nio.ByteBuffer.allocate(12).putInt(16).putInt(dataSize).put(version.toByte()).array()

    @Test fun framerRejectsImplausibleHeadersInsteadOfSwallowingLaterPackets() {
        val good = receiverPacket("MVL28") + receiverPacket("AMT01")
        val cases = mapOf(
            "payload not starting with '!'" to header(30_000) + "xx".toByteArray(),
            "data size over 64 KiB" to header(0x0F0000) + "!1".toByteArray(),
            "wrong version byte" to header(10, version = 7) + "!1PWR01\n".toByteArray(),
        )
        for ((what, junk) in cases) {
            val stream = junk + good
            assertEquals(what, listOf("MVL28", "AMT01"), IscpFramer().feed(stream, stream.size).map { it.toString() })
        }
    }

    @Test fun framerGrowsForLargePackets() {
        val big = receiverPacket("NRI" + "x".repeat(40_000))
        assertEquals(40_000, IscpFramer().feed(big, big.size).single().param.length)
    }

    /**
     * Fuzz: real packets from both captures with random garbage between them, fed in random
     * chunk sizes. The framer must never throw and must recover every real message in order.
     */
    @Test fun framerRecoversRealPacketsFromRandomGarbageAndChunking() {
        val real = (Captures.messages(Captures.sessionStandby) + Captures.messages(Captures.bytes("session_on_pcm_plii.bin")))
            .map { it.toString() }
        repeat(200) { seed ->
            val rnd = java.util.Random(seed.toLong())
            val expected = List(30) { real[rnd.nextInt(real.size)] }
            val stream = java.io.ByteArrayOutputStream()
            for (m in expected) {
                val junk = ByteArray(rnd.nextInt(40)).also(rnd::nextBytes)
                stream.write(junk)
                stream.write(receiverPacket(m))
            }
            val bytes = stream.toByteArray()
            val f = IscpFramer()
            val out = mutableListOf<String>()
            var i = 0
            while (i < bytes.size) {
                val n = minOf(1 + rnd.nextInt(300), bytes.size - i)
                out += f.feed(bytes.copyOfRange(i, i + n), n).map { it.toString() }
                i += n
            }
            // Junk can't form the "ISCP" magic plus a valid header by chance at these sizes,
            // so nothing extra may appear and nothing may be lost.
            assertEquals("seed=$seed", expected, out)
        }
    }

    // ---- codec --------------------------------------------------------------------------

    @Test fun signedLevelParsingEdgeCases() {
        assertNull(Codec.parseSignedLevel(""))
        assertNull(Codec.parseSignedLevel("+"))
        assertNull(Codec.parseSignedLevel("zz"))
        assertEquals(10, Codec.parseSignedLevel(" A "))
        assertEquals(null to null, Codec.parseTone("N/A"))
        assertEquals(6 to null, Codec.parseTone("B+6"))
    }

    @Test fun audioInfoWithMissingFields() {
        assertNull(AudioInfo.parse("N/A"))
        val a = AudioInfo.parse("Analog,,,,Direct,2.0 ch,")!! // real reply with no signal
        assertEquals("Analog", a.input)
        assertEquals("Analog", a.formatKey) // no format field: keyed by input instead
        assertEquals("", AudioInfo.parse(",,,,,")!!.formatKey)
        assertEquals("", AudioInfo.parse("HDMI 1")!!.outputChannels)
    }

    // ---- state reducer ------------------------------------------------------------------

    @Test fun reducerIgnoresUnknownAndUnparsableValues() {
        val s = ReceiverState(power = true, volume = 10, dimmer = 1)
        assertSame(s, s.apply(msg("XYZ01")))
        assertEquals(true, s.apply(msg("PWR99")).power) // unknown bool keeps old value
        assertEquals(10, s.apply(msg("MVLzz")).volume)
        assertEquals(s, s.apply(msg("NRI<not xml")))
        assertEquals(1, s.apply(msg("DIMzz")).dimmer)
    }

    @Test fun levelNaMarksTheControlUnavailableAndValuesDontClearIt() {
        var s = ReceiverState(center = 5).apply(msg("CTLN/A"))
        assertEquals(setOf("CTL"), s.unavailableControls)
        assertEquals(5, s.center)
        s = s.apply(msg("CTL+5")) // query reply with the stored value
        assertEquals(setOf("CTL"), s.unavailableControls)
        s = s.apply(msg("SWLN/A")).apply(msg("TFRN/A")).apply(msg("PWRN/A"))
        assertEquals(setOf("CTL", "SWL", "TFR"), s.unavailableControls)
    }

    @Test fun changingInputClearsTheOldSignalFormat() {
        val pcm = AudioInfo.parse("HDMI 1,PCM,48 kHz,2.0 ch,Direct,2.0 ch,")
        val s = ReceiverState(input = "10", audioInfo = pcm)
        assertNull(s.apply(msg("SLI24")).audioInfo)
        assertEquals(pcm, s.apply(msg("SLI10")).audioInfo) // same input: keep
        assertEquals(pcm, ReceiverState(audioInfo = pcm).apply(msg("SLI10")).audioInfo) // first report: keep
    }

    @Test fun changingListeningModeReEnablesToneButNotOtherLevels() {
        val s = ReceiverState(listeningMode = "01", unavailableControls = setOf("TFR", "CTL"))
        assertEquals(setOf("CTL"), s.apply(msg("LMD00")).unavailableControls)
        assertEquals(setOf("TFR", "CTL"), s.apply(msg("LMD01")).unavailableControls) // no change
    }

    @Test fun audioInfoNaClearsButOtherNaKeepState() {
        val s = ReceiverState(volume = 10, audioInfo = AudioInfo.parse("HDMI 1,PCM,48 kHz,2.0 ch,Direct,2.0 ch,"))
        assertNull(s.apply(msg("IFAN/A")).audioInfo)
        assertEquals(10, s.apply(msg("MVLN/A")).volume)
    }

    @Test fun reducerHandlesEveryTrackedCommand() {
        var s = ReceiverState()
        listOf("PMB01", "MOT01", "CEC00", "DIM02", "ZPW01", "TUN08750", "SLI2b", "LMD0d")
            .forEach { s = s.apply(msg(it)) }
        assertEquals(true, s.phaseMatchingBass)
        assertEquals(true, s.musicOptimizer)
        assertEquals(false, s.cecEnabled)
        assertEquals(2, s.dimmer)
        assertEquals(true, s.zone2Power)
        assertEquals("08750", s.tunerFrequency)
        assertEquals("2B", s.input) // normalised to upper case
        assertEquals("0D", s.listeningMode)
    }

    // ---- profile ------------------------------------------------------------------------

    @Test fun profileRejectsErrorResponsesAndToleratesOddAttributes() {
        assertNull(ReceiverProfile.parse("""<?xml version="1.0"?><response status="ng"></response>"""))
        assertNull(ReceiverProfile.parse("not xml at all <<<"))
        val p = ReceiverProfile.parse(
            """<response status="ok"><device><model>X</model><year>abc</year>
               <zonelist><zone value="1" name="NoId"/><zone id="1" value="1" name="Main" volmax="0" volstep="0"/></zonelist>
               <selectorlist><selector id="1" value="1" name="" zone="zz"/><selector value="1" name="NoId"/></selectorlist>
               <controllist><control value="1"/><control id="Bass" value="0"/></controllist>
               <presetlist><preset band="1" freq="87.5"/></presetlist></device></response>""",
        )!!
        assertEquals(0, p.year)
        assertEquals(80, p.mainVolumeMax) // volmax 0 falls back
        assertEquals(listOf("01"), p.selectors.map { it.id }) // padded; id-less entry skipped
        assertEquals("01", p.selectors.single().name) // empty name falls back to id
        assertEquals(0x0F, p.selectors.single().zoneMask) // unparsable zone = all zones
        assertNull(p.control("Bass")) // disabled
        assertTrue(p.presets.isEmpty())
    }
}

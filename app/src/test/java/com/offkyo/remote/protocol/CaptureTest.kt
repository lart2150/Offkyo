package com.offkyo.remote.protocol

import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.data.apply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests against byte-exact captures from the real TX-NR525 (see resources/captures). */
class CaptureTest {
    private fun resource(name: String): ByteArray =
        requireNotNull(javaClass.getResourceAsStream("/captures/tx-nr525/$name")) { "missing $name" }.readBytes()

    private val session by lazy { resource("session_standby.bin") }

    private val expectedReplies = listOf(
        "PWR00", "MVL24", "AMT00", "SLI10", "LMD01", "IFAN/A", "TFRB00T00", "CTL+5", "SWL00",
        "PMB00", "MOT00", "CEC01", "DIM01", "TUN09730", "ZPW00", "PW3N/A", "ZVLN/A", "SLZ80",
        "NSBON", "PRS00",
    )

    private fun frame(bytes: ByteArray, chunk: Int): List<IscpMessage> {
        val framer = IscpFramer()
        val out = mutableListOf<IscpMessage>()
        var i = 0
        while (i < bytes.size) {
            val n = minOf(chunk, bytes.size - i)
            out += framer.feed(bytes.copyOfRange(i, i + n), n)
            i += n
        }
        return out
    }

    @Test fun discoveryReply() {
        val ecn = resource("ecn_reply.bin")
        val msg = Iscp.parsePacket(ecn, ecn.size)!!
        assertEquals("ECN", msg.cmd)
        val r = Discovery.parseEcn(msg.param, "192.168.1.189")!!
        assertEquals("TX-NR525", r.model)
        assertEquals(60128, r.port)
        assertEquals("DX", r.area)
        assertEquals("0009B0D65FFB", r.identifier)
    }

    @Test fun framesTheSessionRegardlessOfChunking() {
        for (chunk in listOf(1, 3, 16, 17, 1460, 8192, session.size)) {
            val msgs = frame(session, chunk)
            assertEquals("chunk=$chunk", 21, msgs.size)
            assertEquals("chunk=$chunk", "NRI", msgs[0].cmd)
            assertEquals("chunk=$chunk", expectedReplies, msgs.drop(1).map { it.toString() })
        }
    }

    @Test fun sessionReducesToReceiverState() {
        val s = frame(session, 1460).fold(ReceiverState()) { acc, m -> acc.apply(m) }
        assertEquals(false, s.power)
        assertEquals(0x24, s.volume)
        assertEquals(false, s.muted)
        assertEquals("10", s.input)
        assertEquals("01", s.listeningMode)
        assertEquals(0, s.bass)
        assertEquals(0, s.treble)
        assertEquals(5, s.center)
        assertEquals(0, s.subwoofer)
        assertEquals(false, s.phaseMatchingBass)
        assertEquals(false, s.musicOptimizer)
        assertEquals(true, s.cecEnabled)
        assertEquals(1, s.dimmer)
        assertEquals("09730", s.tunerFrequency)
        assertEquals(false, s.zone2Power)
        assertEquals(null, s.audioInfo) // IFAN/A in standby
        assertNotNull(s.profile)
    }

    // ---- powered-on capture: PCM 2.0 upmixed by Dolby PLII Movie --------------------------

    private val sessionOn by lazy { resource("session_on_pcm_plii.bin") }

    @Test fun poweredOnSessionFramesRegardlessOfChunking() {
        for (chunk in listOf(1, 5, 16, 1460, sessionOn.size)) {
            val msgs = frame(sessionOn, chunk)
            assertEquals("chunk=$chunk", 22, msgs.size)
            assertEquals("chunk=$chunk", "NLS", msgs[0].cmd) // unsolicited push before any reply
            assertEquals("chunk=$chunk", "NRI", msgs[1].cmd)
        }
    }

    @Test fun poweredOnSessionReducesToReceiverState() {
        val s = frame(sessionOn, 1460).fold(ReceiverState()) { acc, m -> acc.apply(m) }
        assertEquals(true, s.power)
        assertEquals(0x1B, s.volume)
        assertEquals("10", s.input)
        assertEquals("80", s.listeningMode)
        val a = s.audioInfo!!
        assertEquals("HDMI 1", a.input)
        assertEquals("PCM", a.format)
        assertEquals("48 kHz", a.sampleRate)
        assertEquals("2.0 ch", a.inputChannels)
        assertEquals("4.1 ch", a.outputChannels) // center speaker is off on this unit
        assertEquals("PCM 2.0 ch", s.formatKey)
        // The app's name for LMD80 matches what the receiver itself calls the mode.
        assertEquals(a.listeningMode, ListeningModes.name(s.listeningMode))
    }

    // ---- Dolby D+ 7.1 with a second client connected ----------------------------------------

    @Test fun dolbyPlus71SessionWithRepliesForAnotherClient() {
        val bytes = resource("session_on_71.bin")
        val msgs = frame(bytes, 1460)
        assertEquals(msgs, frame(bytes, 1)) // chunking doesn't matter
        // Replies to the other client's queries arrive here too.
        assertTrue(msgs.count { it.cmd == "IFA" } >= 2)
        val s = msgs.fold(ReceiverState()) { acc, m -> acc.apply(m) }
        assertEquals("Dolby D + 7.1 ch", s.formatKey)
        assertEquals("4.1 ch", s.audioInfo!!.outputChannels)
        assertEquals("40", s.listeningMode)
        assertEquals("Straight Decode", ListeningModes.name(s.listeningMode))
        assertEquals(true, s.phaseMatchingBass)
        assertTrue(s.unavailableControls.isEmpty())
    }

    @Test fun bothCapturesDescribeTheSameReceiver() {
        val nri = { b: ByteArray -> frame(b, b.size).first { it.cmd == "NRI" }.param }
        assertEquals(ReceiverProfile.parse(nri(session)), ReceiverProfile.parse(nri(sessionOn)))
    }

    @Test fun parsesTheNriProfile() {
        val nri = frame(session, session.size).first { it.cmd == "NRI" }
        val p = ReceiverProfile.parse(nri.param)!!
        assertEquals("TX-NR525", p.model)
        assertEquals(2013, p.year)
        assertEquals(80, p.mainVolumeMax)
        assertEquals(0, p.zones.first { it.id == 2 }.volMax)

        // Disabled/duplicate entries dropped, names trimmed, ids uppercased, 0x80 bit masked.
        assertEquals(
            listOf("BD/DVD", "Tivo", "GAME", "PC", "AUX", "AM", "FM", "TV/CD", "NET", "USB(Front)", "USB(Rear)"),
            p.mainSelectors.map { it.name },
        )
        assertEquals(listOf("10", "01", "02", "05", "03", "25", "24", "23", "2B", "29", "2A"), p.mainSelectors.map { it.id })
        assertEquals(3, p.selectors.first { it.id == "2B" }.zoneMask)
        assertFalse(p.mainSelectors.any { it.id == "80" }) // "Source" is zone-2 only

        val bass = p.control("Bass")!!
        assertEquals(-10, bass.min); assertEquals(10, bass.max); assertEquals(2, bass.step)
        assertEquals(-15, p.control("Subwoofer Level")!!.min)
        assertTrue(p.has("Phase Matching Bass"))
        assertTrue(p.has("BD Control(CEC)"))
        assertTrue(p.has("TV Control(CEC)"))
        assertFalse(p.has("Menu"))
        assertFalse(p.has("LMD Direct"))
        assertFalse(p.has("Music Optimizer")) // not listed, though MOTQSTN answers
        assertEquals(40, p.presets.size)
    }
}

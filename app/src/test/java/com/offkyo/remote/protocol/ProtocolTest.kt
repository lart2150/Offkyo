package com.offkyo.remote.protocol

import com.offkyo.remote.data.ReceiverState
import com.offkyo.remote.data.apply
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProtocolTest {
    @Test fun encodesPwr01ExactlyLikeTheOfficialApp() {
        val expected = "49 53 43 50 00 00 00 10 00 00 00 08 01 00 00 00 21 31 50 57 52 30 31 0A"
            .split(' ').map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, Iscp.encode("PWR01"))
    }

    private fun reply(msg: String, eof: Char = '\u001A'): ByteArray {
        val body = "!1$msg$eof\r\n".toByteArray()
        val header = java.nio.ByteBuffer.allocate(16).put("ISCP".toByteArray()).putInt(16).putInt(body.size)
            .put(1).put(byteArrayOf(0, 0, 0)).array()
        return header + body
    }

    @Test fun framerHandlesMergedAndSplitPackets() {
        val stream = reply("MVL1C") + reply("AMT00") + reply("SLI10")
        val framer = IscpFramer()
        val out = mutableListOf<IscpMessage>()
        // Feed in awkward chunks.
        stream.toList().chunked(7).forEach { chunk -> out += framer.feed(chunk.toByteArray(), chunk.size) }
        assertEquals(listOf("MVL1C", "AMT00", "SLI10"), out.map { it.toString() })
    }

    @Test fun discoveryReplyWithPaddingAndX19() {
        val pkt = reply("ECNTX-NR525/60128/DX/0009B0D65FFB", '\u0019') + ByteArray(200)
        val msg = Iscp.parsePacket(pkt, pkt.size)!!
        assertEquals("ECN", msg.cmd)
        val r = Discovery.parseEcn(msg.param, "192.168.1.189")!!
        assertEquals("TX-NR525", r.model)
        assertEquals(60128, r.port)
        assertEquals("0009B0D65FFB", r.identifier)
    }

    @Test fun signedLevels() {
        assertEquals("00", Codec.signedLevel(0))
        assertEquals("+A", Codec.signedLevel(10))
        assertEquals("-F", Codec.signedLevel(-15))
        assertEquals(5, Codec.parseSignedLevel("+5"))
        assertEquals(-12, Codec.parseSignedLevel("-C"))
        assertEquals(0, Codec.parseSignedLevel("00"))
        assertNull(Codec.parseSignedLevel("N/A"))
    }

    @Test fun toneReply() {
        assertEquals(4 to -2, Codec.parseTone("B+4T-2"))
        assertEquals(0 to 0, Codec.parseTone("B00T00"))
        assertEquals(10 to -10, Codec.parseTone("B+AT-A"))
    }

    @Test fun audioInfo() {
        val a = AudioInfo.parse("HDMI 1,PCM,48 kHz,2.0 ch,Direct,2.0 ch,")!!
        assertEquals("HDMI 1", a.input)
        assertEquals("PCM 2.0 ch", a.formatKey)
    }

    @Test fun stateReducer() {
        var s = ReceiverState()
        listOf("PWR01", "MVL1C", "AMT00", "SLI10", "LMD01", "TFRB+4T-2", "CTL+5", "SWL00", "PMB00", "ZVLN/A")
            .forEach { s = s.apply(IscpMessage(it.take(3), it.drop(3))) }
        assertEquals(true, s.power)
        assertEquals(28, s.volume)
        assertEquals(false, s.muted)
        assertEquals("10", s.input)
        assertEquals("01", s.listeningMode)
        assertEquals(4, s.bass)
        assertEquals(-2, s.treble)
        assertEquals(5, s.center)
        assertEquals(0, s.subwoofer)
        // N/A leaves state alone
        assertEquals(28, s.apply(IscpMessage("MVL", "N/A")).volume)
    }

    @Test fun framerSurvivesCorruptHeaders() {
        // Header size that would overflow headerSize + dataSize, followed by a valid packet.
        val bad = "ISCP".toByteArray() + java.nio.ByteBuffer.allocate(12).putInt(0x7FFFFFF0).putInt(8).put(1).array()
        val msgs = IscpFramer().let { f -> val b = bad + reply("PWR01"); f.feed(b, b.size) }
        assertEquals(listOf("PWR01"), msgs.map { it.toString() })
    }

    @Test fun ecnRejectsOutOfRangePort() {
        assertEquals(Iscp.DEFAULT_PORT, Discovery.parseEcn("TX-X/99999/DX/ID", "1.2.3.4")!!.port)
    }

    @Test fun halfDbVolumeStepDoublesRawRange() {
        val p = ReceiverProfile.Fallback.copy(zones = listOf(Zone(1, "Main", true, 100, 0.5f)))
        assertEquals(200, p.mainVolumeMax)
        assertEquals(80, ReceiverProfile.Fallback.mainVolumeMax)
    }
}

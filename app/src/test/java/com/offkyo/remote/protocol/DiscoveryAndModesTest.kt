package com.offkyo.remote.protocol

import com.offkyo.remote.testing.Captures
import com.offkyo.remote.testing.receiverPacket
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DiscoveryAndModesTest {

    /** A UDP responder that answers every ECNQSTN with the captured reply, after some junk. */
    private class FakeEcnResponder : AutoCloseable {
        val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val queries = AtomicInteger()

        init {
            thread(isDaemon = true) {
                val buf = ByteArray(512)
                while (!socket.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    runCatching { socket.receive(p) }.getOrNull() ?: break
                    val msg = Iscp.parsePacket(p.data, p.length) ?: continue
                    if (msg.cmd != "ECN" || msg.param != "QSTN") continue
                    queries.incrementAndGet()
                    for (reply in listOf(byteArrayOf(1, 2, 3), receiverPacket("PWR01"), Captures.ecnReply)) {
                        socket.send(DatagramPacket(reply, reply.size, p.address, p.port))
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    @Test fun discoveryFindsTheReceiverOnceDespiteRepeatedQueries() = runBlocking {
        FakeEcnResponder().use { responder ->
            val found = DatagramSocket().use { s ->
                Discovery.scanOn(s, listOf(InetAddress.getLoopbackAddress()), responder.socket.localPort, durationMs = 700, resendMs = 200).toList()
            }
            assertTrue("queries=${responder.queries.get()}", responder.queries.get() >= 2)
            assertEquals(1, found.size)
            with(found.single()) {
                assertEquals("TX-NR525", model)
                assertEquals("127.0.0.1", host)
                assertEquals(60128, port)
                assertEquals("0009B0D65FFB", identifier)
            }
        }
    }

    @Test fun discoveryWithNoReceiverEndsEmptyAfterTheDuration() = runBlocking {
        val silent = DatagramSocket(0, InetAddress.getLoopbackAddress())
        val start = System.currentTimeMillis()
        val found = silent.use { target ->
            DatagramSocket().use { s -> Discovery.scanOn(s, listOf(InetAddress.getLoopbackAddress()), target.localPort, 300).toList() }
        }
        assertTrue(found.isEmpty())
        assertTrue(System.currentTimeMillis() - start >= 300)
    }

    @Test fun ecnParsingEdgeCases() {
        assertEquals(null, Discovery.parseEcn("TX-NR525/60128/DX", "h")) // too few fields
        assertEquals(Iscp.DEFAULT_PORT, Discovery.parseEcn("M/abc/DX/ID", "h")!!.port)
        assertEquals(Iscp.DEFAULT_PORT, Discovery.parseEcn("M/0/DX/ID", "h")!!.port)
        assertEquals(60129, Discovery.parseEcn(" M / 60129 / XX / ID ", "h")!!.port)
    }

    // ---- listening modes ----------------------------------------------------------------

    private val probedAccepted = setOf("00", "01", "03", "05", "06", "08", "09", "0A", "0B", "0C", "0D", "0E", "0F", "13", "80", "81", "82", "83", "86")

    @Test fun offeredModesHaveUniqueCodesAndLeaveOutTheSurroundAlias() {
        val codes = ListeningModes.groups.flatMap { it.modes }.map { it.code }
        assertEquals(codes.size, codes.toSet().size)
        assertFalse("02" in codes) // answered as 80 on the TX-NR525
        assertTrue(codes.all { it.length == 2 && it == it.uppercase() })
    }

    @Test fun everyModeTheReceiverAcceptedIsOffered() {
        val codes = ListeningModes.groups.flatMap { it.modes }.map { it.code }.toSet()
        assertTrue((probedAccepted - codes).toString(), codes.containsAll(probedAccepted))
    }

    @Test fun modeNames() {
        assertEquals("Straight Decode", ListeningModes.name("40"))
        assertEquals("Dolby PLII Movie", ListeningModes.name("80"))
        assertEquals("THX", ListeningModes.name("04")) // reported-only code
        assertEquals("Theater-Dimensional", ListeningModes.name("0d")) // case-insensitive
        assertEquals("Mode 7E", ListeningModes.name("7E"))
        assertEquals("—", ListeningModes.name(null))
    }
}

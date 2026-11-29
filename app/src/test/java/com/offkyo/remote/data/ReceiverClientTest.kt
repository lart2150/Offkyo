package com.offkyo.remote.data

import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.testing.FakeReceiver
import com.offkyo.remote.testing.receiverPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ReceiverClient against [FakeReceiver] over a real localhost TCP socket. */
class ReceiverClientTest {
    private val fast = ReceiverClient.Timing(
        connectTimeoutMs = 500,
        sendSpacingMs = 20,
        modeConfirmTimeoutMs = 400,
        watchdogTickMs = 100,
        pollWhenQuietMs = 400,
        dropWhenQuietMs = 1_200,
        reconnectBaseMs = 50,
        reconnectMaxMs = 200,
        requeryAfterInputMs = 100,
        requeryAfterInputLateMs = 250,
        requeryAfterModeMs = 50,
    )

    private val fake = FakeReceiver()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var client = ReceiverClient(scope, fast)

    @After fun tearDown() {
        client.disconnect()
        scope.cancel()
        fake.close()
    }

    // ---- helpers ------------------------------------------------------------------------

    private fun awaitState(timeoutMs: Long = 3_000, what: String = "state", predicate: (ReceiverState) -> Boolean): ReceiverState =
        runBlocking {
            try {
                withTimeout(timeoutMs) { client.state.first(predicate) }
            } catch (e: Exception) {
                throw AssertionError("timed out waiting for $what; last=${client.state.value}", e)
            }
        }

    private fun awaitTrue(timeoutMs: Long = 3_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting for $what; fake got ${fake.commands()}")
    }

    /** Connects and waits until the whole initial query batch has been answered. */
    private fun connectAndSettle(): ReceiverState {
        client.connect("127.0.0.1", fake.port)
        awaitTrue(what = "initial queries") { ReceiverClient.INITIAL_QUERIES.all { fake.count(it) >= 1 } }
        return awaitState(what = "initial state") { it.connected && it.profile != null && it.zone2Power != null }
    }

    // ---- connection and initial state ---------------------------------------------------

    @Test fun connectsQueriesProfileFirstAndAppliesCapturedState() {
        val s = connectAndSettle()
        val cmds = fake.commands()
        assertEquals("NRIQSTN", cmds.first())
        assertTrue(cmds.containsAll(ReceiverClient.INITIAL_QUERIES))

        assertEquals("TX-NR525", s.profile!!.model)
        assertEquals(false, s.power)
        assertEquals(0x24, s.volume)
        assertEquals("10", s.input)
        assertEquals("01", s.listeningMode)
        assertEquals(5, s.center)
        assertEquals(true, s.cecEnabled)
        assertEquals(null, s.audioInfo)
    }

    @Test fun sendsPacketsAtLeast100msApart() {
        client = ReceiverClient(scope, fast.copy(sendSpacingMs = 100))
        connectAndSettle()
        val times = fake.received.map { it.atNanos }
        val gapsMs = times.zipWithNext { a, b -> (b - a) / 1_000_000.0 }
        assertTrue("gaps: $gapsMs", gapsMs.isNotEmpty())
        // Allow a little scheduler jitter; anything near 0 would mean no pacing at all.
        assertTrue("min gap ${gapsMs.min()} ms", gapsMs.min() >= 90.0)
    }

    @Test fun coalescesSliderValuesSoOnlyTheLatestGoesOut() {
        connectAndSettle()
        repeat(20) { v -> client.send("MVL" + Codec.hex2(v + 1), "MVL") }
        awaitState(what = "final volume") { it.volume == 20 }
        val volumeSets = fake.commands().filter { it.startsWith("MVL") && it != "MVLQSTN" }
        assertEquals("MVL14", volumeSets.last())
        assertTrue("sent $volumeSets", volumeSets.size <= 3)
    }

    @Test fun repeatedStepCommandsAreNotCoalesced() {
        connectAndSettle()
        repeat(5) { client.send("MVLUP") }
        awaitState(what = "volume +5") { it.volume == 0x24 + 5 }
        assertEquals(5, fake.count("MVLUP"))
    }

    // ---- inbound messages are state ------------------------------------------------------

    @Test fun echoesAndUnsolicitedPushesBothUpdateState() {
        connectAndSettle()
        client.send("SLI24", "SLI")
        awaitState(what = "input FM") { it.input == "24" }

        fake.push("MVL30") // someone turned the knob
        awaitState(what = "pushed volume") { it.volume == 0x30 }

        client.send("TFRB+4", "TFRB")
        awaitState(what = "bass +4") { it.bass == 4 && it.treble == 0 }
    }

    @Test fun survivesGarbageOnTheLine() {
        connectAndSettle()
        fake.pushRaw(byteArrayOf(0, 1, 2, 'I'.code.toByte(), 'S'.code.toByte(), 9, 9) + receiverPacket("MVL31"))
        val s = awaitState(what = "volume after garbage") { it.volume == 0x31 }
        assertTrue(s.connected)
    }

    @Test fun cecCommandsAreSentWithoutWaitingForAReply() {
        connectAndSettle()
        client.send("CTVPOWER")
        client.send("SLI24", "SLI") // queued behind it; proves the queue didn't stall
        awaitState(what = "input after CEC") { it.input == "24" }
        assertEquals(1, fake.count("CTVPOWER"))
    }

    @Test fun commandsWhileDisconnectedAreDropped() {
        assertFalse(client.send("PWR01"))
        client.selectListeningMode("80")
        Thread.sleep(fast.modeConfirmTimeoutMs + 100)
        assertTrue(fake.received.isEmpty())
        assertTrue(client.state.value.rejectedModes.isEmpty())
    }

    // ---- follow-up queries ---------------------------------------------------------------

    @Test fun powerOnRequeriesEverything() {
        connectAndSettle() // capture is in standby
        assertEquals(1, fake.count("MVLQSTN"))
        client.send("PWR01", "PWR")
        awaitState(what = "power on") { it.power == true }
        awaitTrue(what = "re-query after power on") { fake.count("MVLQSTN") == 2 && fake.count("SLIQSTN") == 2 }
        assertEquals(1, fake.count("NRIQSTN")) // profile isn't re-fetched
    }

    @Test fun inputChangeRequeriesModeAndFormatTwice() {
        connectAndSettle()
        client.send("SLI24", "SLI")
        awaitTrue(what = "delayed LMD/IFA queries") { fake.count("LMDQSTN") >= 2 && fake.count("IFAQSTN") >= 3 }
    }

    // ---- listening-mode rejection (PROTOCOL.md §6.1) --------------------------------------

    @Test fun acceptedModeIsSelectedAndNotRejected() {
        connectAndSettle()
        client.selectListeningMode("80")
        val s = awaitState(what = "mode 80") { it.listeningMode == "80" }
        assertFalse(s.isModeRejected("80"))
    }

    @Test fun explicitNaMarksModeRejectedForTheCurrentFormat() {
        connectAndSettle()
        client.selectListeningMode("40")
        val s = awaitState(what = "40 rejected") { it.isModeRejected("40") }
        assertEquals("01", s.listeningMode) // N/A doesn't change the mode
        assertEquals(setOf("40"), s.rejectedModes[s.formatKey])
    }

    @Test fun acceptingAModeLaterClearsItsRejection() {
        connectAndSettle()
        fake.acceptedModes = emptySet()
        client.selectListeningMode("82")
        awaitState(what = "82 rejected") { it.isModeRejected("82") }
        fake.acceptedModes = setOf("82") // e.g. a different signal now
        client.selectListeningMode("82")
        awaitState(what = "82 accepted") { it.listeningMode == "82" && !it.isModeRejected("82") }
    }

    @Test fun timeoutWithoutReplyDoesNotRejectTheMode() {
        connectAndSettle()
        fake.silent = true
        client.selectListeningMode("81")
        Thread.sleep(fast.modeConfirmTimeoutMs + 200)
        assertFalse(client.state.value.isModeRejected("81"))
    }

    @Test fun anEarlierEchoArrivingFirstDoesNotRejectTheNewMode() {
        connectAndSettle()
        fake.silent = true
        client.selectListeningMode("06")
        awaitTrue(what = "LMD06 sent") { fake.count("LMD06") == 1 }
        fake.push("LMD03") // late echo of a previous selection
        awaitState(what = "late echo applied") { it.listeningMode == "03" }
        assertFalse(client.state.value.isModeRejected("06"))
        fake.push("LMD06")
        val s = awaitState(what = "mode 06") { it.listeningMode == "06" }
        assertFalse(s.isModeRejected("06"))
    }

    // Verbatim IFA replies from the TX-NR525 (captures/tx-nr525/README.md).
    private val pcmStereo = "IFAHDMI 1,PCM,48 kHz,2.0 ch,Dolby PLII Movie,4.1 ch,"
    private val dolbyPlus = "IFAHDMI 1,Dolby D +,48 kHz,5.1 ch,Dolby D +,4.1 ch,"

    @Test fun rejectionsArePerSignalFormat() {
        connectAndSettle()
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        client.selectListeningMode("40") // Straight Decode: N/A on PCM
        awaitState(what = "40 rejected on PCM") { it.isModeRejected("40") }

        fake.change(dolbyPlus)
        val dolby = awaitState(what = "Dolby format") { it.formatKey == "Dolby D + 5.1 ch" }
        assertFalse("still offered on Dolby", dolby.isModeRejected("40"))

        fake.change(pcmStereo)
        awaitState(what = "rejected again on PCM") { it.formatKey == "PCM 2.0 ch" && it.isModeRejected("40") }
    }

    @Test fun rejectionsSurviveReconnectsAndNewConnects() {
        fake.set("IFA", pcmStereo.drop(3)) // receiver keeps reporting PCM
        connectAndSettle()
        client.selectListeningMode("40")
        awaitState(what = "40 rejected") { it.isModeRejected("40") }

        fake.dropConnection() // automatic reconnect
        awaitTrue(what = "reconnected") { fake.connections.get() == 2 }
        awaitState(what = "connected again") { it.connected && it.formatKey == "PCM 2.0 ch" }
        assertTrue(client.state.value.isModeRejected("40"))

        client.connect("127.0.0.1", fake.port) // explicit connect (e.g. app resumed)
        val s = awaitState(what = "connected after connect()") { it.connected && it.formatKey == "PCM 2.0 ch" }
        assertTrue(s.isModeRejected("40"))
    }

    // ---- receivers without NRI ------------------------------------------------------------

    @Test fun worksWithTheFallbackProfileWhenNriIsNeverAnswered() {
        fake.forget("NRI")
        client.connect("127.0.0.1", fake.port)
        awaitTrue(what = "initial queries") { ReceiverClient.INITIAL_QUERIES.all { fake.count(it) >= 1 } }
        val s = awaitState(what = "state without profile") { it.connected && it.zone2Power != null }
        assertEquals(null, s.profile)
        assertEquals(com.offkyo.remote.protocol.ReceiverProfile.Fallback, s.effectiveProfile)
        assertEquals(80, s.effectiveProfile.mainVolumeMax)
        client.send("SLI24", "SLI")
        awaitState(what = "still controllable") { it.input == "24" }
    }

    // ---- connection lifecycle ------------------------------------------------------------

    @Test fun reconnectsAndRequeriesAfterTheReceiverDropsTheConnection() {
        connectAndSettle()
        fake.dropConnection()
        awaitTrue(what = "second connection") { fake.connections.get() == 2 }
        awaitTrue(what = "profile re-fetched") { fake.count("NRIQSTN") == 2 }
        awaitState(what = "connected again") { it.connected }
    }

    @Test fun watchdogPollsWhenQuietThenDropsAndReconnects() {
        connectAndSettle()
        val pollsBefore = fake.count("PWRQSTN")
        fake.silent = true
        awaitTrue(what = "keep-alive poll") { fake.count("PWRQSTN") > pollsBefore }
        awaitTrue(timeoutMs = 4_000, what = "reconnect after silence") { fake.connections.get() >= 2 }
    }

    @Test fun disconnectGoesIdleAndStaysIdle() {
        connectAndSettle()
        client.disconnect()
        assertEquals(ConnectionStatus.Idle, client.state.value.status)
        Thread.sleep(500)
        assertEquals(ConnectionStatus.Idle, client.state.value.status)
        assertEquals(1, fake.connections.get())
    }

    @Test fun supersededConnectionAttemptDoesNotOverwriteTheLiveSession() {
        // Non-routable address: the first attempt hangs in connect() until its timeout.
        client.connect("10.255.255.1", fake.port)
        Thread.sleep(150) // let the first session actually block inside connect()
        client.connect("127.0.0.1", fake.port)
        awaitState(what = "connected") { it.connected }
        Thread.sleep(fast.connectTimeoutMs + 300L) // the stale attempt has timed out by now
        val s = client.state.value
        assertEquals(ConnectionStatus.Connected, s.status)
        assertEquals("127.0.0.1", s.host)
        assertTrue(client.send("SLI24", "SLI"))
        awaitState(what = "still usable") { it.input == "24" }
    }

    @Test fun connectionRefusedKeepsRetrying() {
        val deadPort = java.net.ServerSocket(0).use { it.localPort } // closed again: nothing listens
        client.connect("127.0.0.1", deadPort)
        val s = awaitState(what = "reconnecting") { it.status == ConnectionStatus.Reconnecting }
        assertTrue(s.lastError != null)
    }
}

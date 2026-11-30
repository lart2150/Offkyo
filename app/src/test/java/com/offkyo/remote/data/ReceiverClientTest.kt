package com.offkyo.remote.data

import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.testing.FakeReceiver
import com.offkyo.remote.testing.receiverPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
        formatPollMs = 60_000, // off for most tests; the poll tests set their own
        firstReplyTimeoutMs = 300,
        notRespondingAfterMs = 700,
        notRespondingRetryBaseMs = 50,
    )

    /** Short sessions so several silent retries fit in a test. */
    private val quickSilence = fast.copy(
        firstReplyTimeoutMs = 150, notRespondingAfterMs = 250, dropWhenQuietMs = 400,
        pollWhenQuietMs = 150, watchdogTickMs = 50, notRespondingRetryBaseMs = 100,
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

    @Test fun quickTapsEachSendOneStep() {
        connectAndSettle()
        repeat(5) {
            assertTrue(client.step("MVLUP"))
            Thread.sleep(60) // fast human tapping is still slower than the send spacing
        }
        awaitState(what = "volume +5") { it.volume == 0x24 + 5 }
        assertEquals(5, fake.count("MVLUP"))
    }

    @Test fun heldStepCommandsDontBuildABacklog() {
        connectAndSettle()
        // A held key repeats far faster than commands can be sent.
        val accepted = (1..30).count { client.step("MVLUP") }
        Thread.sleep(500)
        val sent = fake.count("MVLUP")
        assertTrue("accepted=$accepted sent=$sent", sent <= ReceiverClient.MAX_QUEUED_STEPS + 1)
        assertEquals(sent, accepted)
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

    @Test fun noDuplicateQueryBurstWhenConnectingToAReceiverThatIsAlreadyOn() {
        fake.set("PWR", "01")
        connectAndSettle()
        Thread.sleep(fast.requeryAfterInputLateMs + 200)
        for (q in listOf("MVLQSTN", "SLIQSTN", "LMDQSTN", "IFAQSTN")) assertEquals(q, 1, fake.count(q))
    }

    @Test fun delayedQueriesFromAnOldSessionAreCancelled() {
        connectAndSettle()
        client.send("SLI24", "SLI") // schedules LMD/IFA re-queries
        awaitState(what = "input FM") { it.input == "24" }
        client.disconnect()
        connectAndSettle()
        Thread.sleep(fast.requeryAfterInputLateMs + 200)
        assertEquals("one IFA query per session", 2, fake.count("IFAQSTN"))
    }

    @Test fun aSilentFormatChangeIsPickedUpByThePoll() {
        client = ReceiverClient(scope, fast.copy(formatPollMs = 300))
        fake.set("PWR", "01")
        fake.change(dolbyPlus)
        connectAndSettle()
        awaitState(what = "Dolby D+ 5.1") { it.formatKey == "Dolby D + 5.1 ch" }
        // Stream goes from 5.1 to 7.1: same mode, so the real receiver pushes nothing.
        fake.set("IFA", "HDMI 1,Dolby D +,48 kHz,7.1 ch,Dolby D +,4.1 ch,")
        awaitState(what = "Dolby D+ 7.1 via poll") { it.formatKey == "Dolby D + 7.1 ch" }
    }

    @Test fun theFormatIsNotPolledInStandby() {
        client = ReceiverClient(scope, fast.copy(formatPollMs = 100))
        connectAndSettle() // standby capture
        Thread.sleep(600)
        assertEquals(1, fake.count("IFAQSTN"))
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
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        client.selectListeningMode("40")
        val s = awaitState(what = "40 rejected") { it.isModeRejected("40") }
        assertEquals("01", s.listeningMode) // N/A doesn't change the mode
        assertEquals(setOf("40"), s.rejectedModes[s.formatKey])
    }

    @Test fun acceptingAModeLaterClearsItsRejection() {
        connectAndSettle()
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        fake.acceptedModes = emptySet()
        client.selectListeningMode("82")
        awaitState(what = "82 rejected") { it.isModeRejected("82") }
        fake.acceptedModes = setOf("82") // e.g. a different signal now
        client.selectListeningMode("82")
        awaitState(what = "82 accepted") { it.listeningMode == "82" && !it.isModeRejected("82") }
    }

    @Test fun naWithAnUnknownFormatIsNotLearned() {
        val s0 = connectAndSettle()
        assertEquals("", s0.formatKey) // standby capture: IFAN/A
        client.selectListeningMode("40")
        awaitTrue(what = "LMD40 answered") { fake.count("LMD40") == 1 }
        Thread.sleep(200)
        assertTrue(client.state.value.rejectedModes.isEmpty())
    }

    @Test fun quickSuccessiveTapsBlameTheModeThatWasActuallyRejected() {
        connectAndSettle()
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        fake.replyDelayMs = 150 // N/A for the first tap arrives after the second is sent
        client.selectListeningMode("07") // Mono Movie: N/A on this unit
        awaitTrue(what = "LMD07 on the wire") { fake.count("LMD07") == 1 }
        client.selectListeningMode("00") // Stereo: accepted
        val s = awaitState(what = "stereo selected") { it.listeningMode == "00" }
        assertTrue("07 rejected", s.isModeRejected("07"))
        assertFalse("00 not rejected", s.isModeRejected("00"))
    }

    @Test fun aRedirectedModeDoesNotTakeTheBlameForALaterRejection() {
        connectAndSettle()
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        fake.redirectModes = mapOf("02" to "80") // real TX-NR525 behaviour (PROTOCOL.md §6.1)
        fake.replyDelayMs = 150
        client.selectListeningMode("02")
        awaitTrue(what = "LMD02 on the wire") { fake.count("LMD02") == 1 }
        client.selectListeningMode("07") // N/A on this unit
        val s = awaitState(what = "07 rejected") { it.isModeRejected("07") }
        assertFalse("02 must not be blamed", s.isModeRejected("02"))
        assertEquals("80", s.listeningMode)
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

    @Test fun rejectionsAreForgottenWhenSwitchingToAnotherReceiver() {
        connectAndSettle()
        fake.change(pcmStereo)
        awaitState(what = "PCM format") { it.formatKey == "PCM 2.0 ch" }
        client.selectListeningMode("40")
        awaitState(what = "40 rejected") { it.rejectedModes.isNotEmpty() }
        client.connect("127.0.0.2", fake.port) // a different receiver
        assertTrue(client.state.value.rejectedModes.isEmpty())
    }

    // ---- refused level controls -----------------------------------------------------------

    @Test fun aRefusedLevelControlIsMarkedUnavailableUntilRetriedOrReconnected() {
        fake.refuseSets = setOf("CTL") // center speaker off in setup: the TX-NR525 answers CTLN/A
        connectAndSettle()
        client.send("CTL+3", "CTL")
        val s = awaitState(what = "center unavailable") { "CTL" in it.unavailableControls }
        assertEquals(5, s.center) // the stored value is unchanged

        // The receiver still answers queries with the stored value; that must not clear it.
        client.send("CTLQSTN", "CTLQSTN")
        awaitTrue(what = "CTL queried") { fake.count("CTLQSTN") >= 2 }
        Thread.sleep(100)
        assertTrue("CTL" in client.state.value.unavailableControls)

        client.retryControl("CTL")
        assertFalse("CTL" in client.state.value.unavailableControls)

        client.send("CTL+3", "CTL")
        awaitState(what = "unavailable again") { "CTL" in it.unavailableControls }
        client.connect("127.0.0.1", fake.port)
        assertTrue(client.state.value.unavailableControls.isEmpty())
    }

    @Test fun retryingARefusedControlQueriesItAgain() {
        fake.refuseSets = setOf("CTL")
        connectAndSettle()
        client.send("CTL+3", "CTL")
        awaitState(what = "center unavailable") { "CTL" in it.unavailableControls }
        val before = fake.count("CTLQSTN")
        client.retryControl("CTL")
        awaitTrue(what = "CTL re-queried") { fake.count("CTLQSTN") == before + 1 }
    }

    @Test fun aReconnectStartsWithEveryControlEnabled() {
        fake.refuseSets = setOf("CTL")
        connectAndSettle()
        client.send("CTL+3", "CTL")
        awaitState(what = "center unavailable") { "CTL" in it.unavailableControls }
        fake.dropConnection()
        awaitTrue(what = "reconnected") { fake.connections.get() == 2 }
        awaitState(what = "controls enabled again") { it.connected && it.unavailableControls.isEmpty() }
    }

    @Test fun otherLevelControlsStayUsableWhenOneIsRefused() {
        fake.refuseSets = setOf("CTL")
        connectAndSettle()
        client.send("CTL+3", "CTL")
        client.send("SWL-2", "SWL")
        val s = awaitState(what = "sub changed") { it.subwoofer == -2 }
        assertEquals(setOf("CTL"), s.unavailableControls)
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

    @Test fun aStuckPartialPacketCountsAsSilenceSoTheWatchdogReconnects() {
        connectAndSettle()
        // Plausible header announcing 30 000 bytes that never come: later replies get swallowed.
        val header = "ISCP".toByteArray() + java.nio.ByteBuffer.allocate(12).putInt(16).putInt(30_000).put(1).array()
        fake.pushRaw(header + "!1MVL".toByteArray())
        awaitTrue(timeoutMs = 4_000, what = "reconnect") { fake.connections.get() >= 2 }
        awaitState(what = "working again") { it.connected && it.profile != null }
    }

    /**
     * Smoke test for switching receivers. The stale-session guard in ReceiverClient covers a
     * window too narrow to hit reliably from here (the old socket closes almost at once), so
     * this checks the outcome, not the guard itself.
     */
    @Test fun switchingReceiversShowsTheNewReceiversState() {
        connectAndSettle()
        FakeReceiver().use { other ->
            other.set("MVL", "10")
            client.connect("127.0.0.1", other.port) // a different receiver (own port, own session)
            // The old receiver keeps talking while its socket is being torn down.
            repeat(20) {
                fake.push("MVL50")
                Thread.sleep(10)
            }
            awaitState(what = "new receiver's volume") { it.connected && it.volume == 0x10 }
            Thread.sleep(200)
            assertEquals(0x10, client.state.value.volume)
        }
    }

    // ---- leaving and returning to the app ----------------------------------------------------

    @Test fun disconnectClosesTheSocketCleanly() {
        connectAndSettle()
        client.disconnect()
        awaitTrue(what = "clean close seen by the receiver") { fake.cleanCloses.get() == 1 }
    }

    @Test fun returningWithinTheGracePeriodKeepsTheSameConnection() {
        client = ReceiverClient(scope, fast.copy(backgroundGraceMs = 600))
        connectAndSettle()
        client.enterBackground()
        Thread.sleep(300)
        assertTrue(client.enterForeground())
        Thread.sleep(600) // past the original deadline
        assertEquals(ConnectionStatus.Connected, client.state.value.status)
        assertEquals(1, fake.connections.get())
        assertEquals(0, fake.cleanCloses.get())
    }

    @Test fun afterTheGracePeriodItDisconnectsCleanly() {
        client = ReceiverClient(scope, fast.copy(backgroundGraceMs = 300))
        connectAndSettle()
        client.enterBackground()
        assertEquals(ConnectionStatus.Connected, client.state.value.status) // not immediately
        awaitState(what = "idle after grace") { it.status == ConnectionStatus.Idle }
        awaitTrue(what = "clean close") { fake.cleanCloses.get() == 1 }
        assertFalse("caller must reconnect", client.enterForeground())
    }

    @Test fun theFormatIsNotPolledInTheBackgroundAndIsRefreshedOnReturn() {
        client = ReceiverClient(scope, fast.copy(formatPollMs = 100, backgroundGraceMs = 10_000))
        fake.set("PWR", "01")
        connectAndSettle()
        client.enterBackground()
        Thread.sleep(150) // let an in-flight poll land
        val before = fake.count("IFAQSTN")
        Thread.sleep(500)
        assertEquals("no polling while hidden", before, fake.count("IFAQSTN"))
        client.enterForeground()
        awaitTrue(what = "refresh on return") { fake.count("IFAQSTN") > before }
    }

    // ---- receiver accepts TCP but doesn't answer (wedged TX-NR525, 2026-11-29) ---------------

    @Test fun aReceiverThatNeverAnswersIsNotRespondingRatherThanConnected() {
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        awaitTrue(what = "TCP accepted") { fake.connections.get() == 1 }
        assertFalse(client.state.value.connected) // TCP alone isn't "connected"
        val s = awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        assertTrue(s.lastError != null)
        assertFalse("commands are not accepted", client.send("PWR01"))
        // Stays "not responding" across the watchdog's reconnects instead of flipping states.
        awaitTrue(timeoutMs = 4_000, what = "a reconnect") { fake.connections.get() >= 2 }
        Thread.sleep(200)
        assertEquals(ConnectionStatus.NotResponding, client.state.value.status)
    }

    @Test fun aHealthyReceiverNeverFlashesNotResponding() {
        fake.set("PWR", "01") // on, so the format poll runs too
        client = ReceiverClient(scope, fast.copy(formatPollMs = 200))
        val seen = java.util.concurrent.CopyOnWriteArrayList<ConnectionStatus>()
        val watcher = scope.launch { client.state.collect { seen += it.status } }
        connectAndSettle()
        Thread.sleep(fast.firstReplyTimeoutMs * 4) // well past the first-reply deadline
        watcher.cancel()
        assertFalse("statuses seen: $seen", ConnectionStatus.NotResponding in seen)
    }

    @Test fun goingSilentMidSessionShowsNotRespondingAndRecovers() {
        connectAndSettle()
        fake.silent = true
        awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        fake.silent = false // e.g. the receiver was unplugged and came back
        awaitState(timeoutMs = 5_000, what = "recovered") { it.connected }
    }

    @Test fun silentRetriesBackOffAndStopAfterFourUntilTheUserRetries() {
        client = ReceiverClient(scope, quickSilence)
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        val paused = awaitState(timeoutMs = 8_000, what = "retries paused") { it.retryPaused }
        assertEquals(ConnectionStatus.NotResponding, paused.status)
        assertEquals("first try + 4 retries", 5, fake.connections.get())
        // Waits between connections grow (each also includes the 400 ms drop timeout).
        val gaps = fake.connectionTimes.zipWithNext { a, b -> b - a }
        assertTrue("gaps $gaps", gaps.zipWithNext().all { (a, b) -> b > a })
        Thread.sleep(1_500)
        assertEquals("no more automatic retries", 5, fake.connections.get())

        fake.silent = false // the user unplugged and replugged the receiver
        client.retryNow()
        val s = awaitState(what = "connected after Retry now") { it.connected && it.profile != null }
        assertFalse(s.retryPaused)
    }

    @Test fun reconnectsToAStuckReceiverProbeWithOneQueryOnly() {
        client = ReceiverClient(scope, quickSilence)
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        awaitTrue(timeoutMs = 4_000, what = "a retry") { fake.connections.get() >= 2 }
        Thread.sleep(150)
        assertEquals("the 7 KB profile is requested once, not on every retry", 1, fake.count("NRIQSTN"))
        assertEquals(1, fake.count("MVLQSTN"))
        fake.silent = false
        // The probe (or keep-alive) is answered, then the full batch follows.
        awaitState(timeoutMs = 4_000, what = "recovered with profile") { it.connected && it.profile != null }
        assertEquals(2, fake.count("NRIQSTN"))
    }

    @Test fun returningToTheAppRetriesAStuckReceiverImmediately() {
        client = ReceiverClient(scope, quickSilence.copy(notRespondingRetryBaseMs = 60_000))
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        Thread.sleep(700) // the silent connection has been dropped; now waiting out a 60 s backoff
        assertEquals(1, fake.connections.get())
        client.enterBackground()
        fake.silent = false
        client.enterForeground()
        awaitState(what = "connected without waiting out the backoff") { it.connected }
        assertEquals("a fresh connection", 2, fake.connections.get())
    }

    @Test fun noKeepAlivePollWhileTheFormatPollAlreadyProvesLiveness() {
        client = ReceiverClient(
            scope,
            fast.copy(formatPollMs = 600, pollWhenQuietMs = 400, notRespondingAfterMs = 1_500, dropWhenQuietMs = 2_000),
        )
        fake.set("PWR", "01")
        connectAndSettle()
        val before = fake.count("PWRQSTN")
        Thread.sleep(2_000)
        assertTrue("format polled", fake.count("IFAQSTN") >= 3)
        assertEquals("no extra keep-alive", before, fake.count("PWRQSTN"))
    }

    @Test fun aReceiverThatIgnoresTheFormatQueryStillGetsKeepAlives() {
        client = ReceiverClient(
            scope,
            fast.copy(formatPollMs = 600, pollWhenQuietMs = 400, notRespondingAfterMs = 1_500, dropWhenQuietMs = 2_000),
        )
        fake.set("PWR", "01")
        fake.forget("IFA") // an older model that never answers IFAQSTN
        connectAndSettle()
        val before = fake.count("PWRQSTN")
        Thread.sleep(3_000)
        assertTrue("keep-alive still sent", fake.count("PWRQSTN") > before)
        assertEquals("no drops", 1, fake.connections.get())
        assertEquals(ConnectionStatus.Connected, client.state.value.status)
    }

    @Test fun rotatingWhileNotRespondingDoesNotReconnect() {
        client = ReceiverClient(scope, quickSilence.copy(notRespondingRetryBaseMs = 60_000))
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        Thread.sleep(700) // dropped; waiting out the backoff
        client.enterForeground() // onStart after a rotation: never went to the background
        Thread.sleep(300)
        assertEquals(1, fake.connections.get())
    }

    @Test fun aReceiverThatHangsUpImmediatelyIsRetriedWithoutPausing() {
        client = ReceiverClient(scope, quickSilence.copy(reconnectBaseMs = 20, reconnectMaxMs = 50))
        fake.hangUpOnConnect = true // e.g. its client slots are all taken
        client.connect("127.0.0.1", fake.port)
        awaitTrue(timeoutMs = 5_000, what = "keeps retrying") { fake.connections.get() >= 8 }
        assertFalse(client.state.value.retryPaused)
        assertFalse(client.state.value.status == ConnectionStatus.NotResponding)
    }

    @Test fun aSilenceDropAlwaysLeavesNotRespondingAndTheNextTryOnlyProbes() {
        // Equal limits: no tick can mark "not responding" before the drop, so only the drop path
        // itself can (in production a 5 s tick often skips the 12-15 s window the same way).
        client = ReceiverClient(
            scope,
            fast.copy(watchdogTickMs = 100, pollWhenQuietMs = 250, notRespondingAfterMs = 1_100, dropWhenQuietMs = 1_100, notRespondingRetryBaseMs = 200),
        )
        connectAndSettle()
        fake.silent = true
        awaitTrue(timeoutMs = 4_000, what = "reconnect after silence") { fake.connections.get() >= 2 }
        Thread.sleep(100)
        assertEquals(ConnectionStatus.NotResponding, client.state.value.status)
        assertEquals("no full batch to a stuck receiver", 1, fake.count("NRIQSTN"))
    }

    @Test fun unpluggingAStuckReceiverChangesNotRespondingToReconnecting() {
        client = ReceiverClient(scope, quickSilence)
        fake.silent = true
        client.connect("127.0.0.1", fake.port)
        awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        fake.close() // now nothing accepts connections at all
        awaitState(timeoutMs = 4_000, what = "reconnecting") { it.status == ConnectionStatus.Reconnecting }
    }

    @Test fun retryNowKeepsStateAndProbesAStillStuckReceiver() {
        client = ReceiverClient(scope, quickSilence.copy(notRespondingRetryBaseMs = 60_000))
        connectAndSettle()
        fake.silent = true
        awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        Thread.sleep(500) // dropped; in a long backoff
        val connections = fake.connections.get()
        client.retryNow()
        awaitTrue(what = "retry connected") { fake.connections.get() == connections + 1 }
        Thread.sleep(150)
        val s = client.state.value
        assertEquals("TX-NR525", s.profile?.model) // the card keeps the model name
        assertEquals("probe only, no new profile request", 1, fake.count("NRIQSTN"))
    }

    @Test fun reconnectingToTheSameReceiverKeepsTheScreenInsteadOfBlanking() {
        connectAndSettle()
        client.disconnect() // e.g. the 30 s grace period ran out
        client.connect("127.0.0.1", fake.port) // back in the app
        val s = client.state.value
        assertEquals(ConnectionStatus.Connecting, s.status)
        assertEquals("TX-NR525", s.profile?.model)
        assertEquals(0x24, s.volume)
        assertTrue("controls stay on screen while reconnecting", s.showControls)
        awaitState(what = "connected") { it.connected }
    }

    @Test fun aDifferentReceiverStartsBlank() {
        connectAndSettle()
        FakeReceiver().use { other ->
            client.connect("127.0.0.2", other.port) // a different receiver (address)
            val s = client.state.value
            assertEquals(null, s.profile)
            assertEquals(null, s.volume)
            assertFalse(s.showControls)
        }
    }

    @Test fun notRespondingTakesOverTheScreenEvenWithKnownValues() {
        client = ReceiverClient(scope, quickSilence)
        connectAndSettle()
        fake.silent = true
        val s = awaitState(what = "not responding") { it.status == ConnectionStatus.NotResponding }
        assertTrue(s.profile != null)
        assertFalse(s.showControls)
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

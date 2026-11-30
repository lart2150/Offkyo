package com.offkyo.remote.data

import android.util.Log
import com.offkyo.remote.protocol.Codec
import com.offkyo.remote.protocol.Commands
import com.offkyo.remote.protocol.Iscp
import com.offkyo.remote.protocol.IscpFramer
import com.offkyo.remote.protocol.IscpMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * One persistent eISCP TCP connection with automatic reconnect.
 *
 * - A reader frames packets and applies every message to [state].
 * - A writer sends queued commands at least [Timing.sendSpacingMs] apart. Slider commands are
 *   coalesced by key so only the latest value goes out; step commands are capped so a held
 *   key can't build a backlog.
 * - CEC commands (`CTV`, `CDV`) never get a reply; nothing here waits for one.
 */
class ReceiverClient(
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
) {
    /** All protocol timings, injectable so tests can run them fast. */
    data class Timing(
        val connectTimeoutMs: Int = 4_000,
        /** Minimum gap between outgoing packets (PROTOCOL.md §1.2). */
        val sendSpacingMs: Long = 100,
        /** How long a sent `LMD<code>` waits for its answer before it's forgotten. */
        val modeConfirmTimeoutMs: Long = 2_500,
        val watchdogTickMs: Long = 5_000,
        /** Poll `PWRQSTN` when nothing has arrived for this long. */
        val pollWhenQuietMs: Long = 5_000,
        /** Drop the connection when nothing has arrived for this long. */
        val dropWhenQuietMs: Long = 15_000,
        val reconnectBaseMs: Long = 1_000,
        val reconnectMaxMs: Long = 10_000,
        val requeryAfterInputMs: Long = 1_500,
        val requeryAfterInputLateMs: Long = 4_000,
        val requeryAfterModeMs: Long = 800,
        /**
         * Re-read the signal format this often while the receiver is on. The TX-NR525 never
         * pushes `IFA`: a format change is only visible when it also changes the mode (which
         * is pushed), e.g. Dolby D 5.1 -> Dolby D+ 7.1 under Straight Decode is silent.
         */
        val formatPollMs: Long = 10_000,
        /**
         * Stay connected this long after the app leaves the screen, so a quick app switch or
         * screen lock doesn't cost a full reconnect. Reconnect churn may wedge the TX-NR525's
         * network module, and eISCP has no goodbye message: closing the socket is the goodbye.
         */
        val backgroundGraceMs: Long = 30_000,
        /**
         * No reply this long after connecting means the receiver isn't responding. It normally
         * answers in ~0.1 s, but can take much longer right after a power cycle; until then the
         * UI says "Connecting…".
         */
        val firstReplyTimeoutMs: Long = 10_000,
        /** Silence this long mid-session (despite the keep-alive poll at 5 s) means not responding. */
        val notRespondingAfterMs: Long = 12_000,
        /**
         * Retry delay after a connection the receiver accepted but never answered; doubles each
         * time (5, 10, 20, 40 s). A stuck receiver shouldn't get a fresh connection every 16 s.
         */
        val notRespondingRetryBaseMs: Long = 5_000,
        /** After this many silent retries, stop until the user asks (Retry now / reopen the app). */
        val maxNotRespondingRetries: Int = 4,
    )

    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    private val outbox = Outbox()
    private var session: Job? = null

    /** Direct mode selections actually written to the socket and not yet answered, oldest first. */
    private val sentModes = ArrayDeque<SentMode>()
    private val delayedQueries = mutableMapOf<String, Job>()

    @Volatile private var lastRx = 0L
    @Volatile private var lastFormatReply = 0L

    /** False while the app is in the background: nobody is looking, so don't poll the format. */
    @Volatile private var visible = true
    private var graceJob: Job? = null

    /**
     * Bumped on every connect/disconnect. A cancelled session's reader can still be draining
     * its socket for a moment; anything it reads after that is ignored.
     */
    private val sessionId = AtomicLong()

    private var lastTarget: Pair<String, Int>? = null

    fun connect(host: String, port: Int = Iscp.DEFAULT_PORT) {
        lastTarget = host to port
        stopSession()
        _state.update {
            if (it.host == host) {
                // Same receiver: keep the last-known values on screen while reconnecting in the
                // background; replies refresh them. Per-connection flags start over.
                it.copy(status = ConnectionStatus.Connecting, lastError = null, unavailableControls = emptySet(), retryPaused = false)
            } else {
                // A different receiver: nothing carries over, including rejected modes.
                ReceiverState(status = ConnectionStatus.Connecting, host = host)
            }
        }
        val id = sessionId.incrementAndGet()
        session = scope.launch(Dispatchers.IO) { runSession(host, port, id) }
    }

    fun disconnect() {
        graceJob?.cancel()
        stopSession()
        _state.update { it.copy(status = ConnectionStatus.Idle) }
    }

    /** The app left the screen: keep the connection for [Timing.backgroundGraceMs], then close it. */
    fun enterBackground() {
        visible = false
        graceJob?.cancel()
        graceJob = scope.launch {
            delay(timing.backgroundGraceMs)
            disconnect()
        }
    }

    /**
     * The app is back. Cancels a pending disconnect and refreshes the signal format, which
     * wasn't polled in the background. Returns false if the grace period already ran out and
     * the caller needs to reconnect.
     */
    fun enterForeground(): Boolean {
        val wasInBackground = !visible
        visible = true
        graceJob?.cancel()
        graceJob = null
        // Coming back counts as the user asking: don't make them wait out a long backoff.
        // (A rotation also runs onStart, but never left the foreground, so it doesn't count.)
        if (wasInBackground && _state.value.status == ConnectionStatus.NotResponding) {
            retryNow()
            return true
        }
        return send("IFAQSTN", coalesceKey = "IFAQSTN") || _state.value.status != ConnectionStatus.Idle
    }

    /**
     * Reconnect right away, skipping any backoff, and restart automatic retries. A receiver
     * that is still "not responding" keeps its state (model, values) and gets the gentle
     * one-query probe, not the full batch.
     */
    fun retryNow() {
        val (host, port) = lastTarget ?: return
        val s = _state.value
        if (s.status != ConnectionStatus.NotResponding || s.host != host) {
            connect(host, port)
            return
        }
        stopSession()
        _state.update { it.copy(retryPaused = false) } // stays NotResponding: the probe path
        val id = sessionId.incrementAndGet()
        session = scope.launch(Dispatchers.IO) { runSession(host, port, id) }
    }

    private fun stopSession() {
        sessionId.incrementAndGet()
        session?.cancel()
        session = null
        resetSessionState()
    }

    /** Clears everything that belongs to one connection: queue, unanswered modes, timers. */
    private fun resetSessionState() {
        outbox.clear()
        synchronized(sentModes) { sentModes.clear() }
        synchronized(delayedQueries) {
            delayedQueries.values.forEach { it.cancel() }
            delayedQueries.clear()
        }
    }

    /**
     * Queue a raw command such as `PWR01`. Commands with the same [coalesceKey] replace each
     * other. At most [maxQueued] identical commands may wait (for step commands like `MVLUP`).
     * Returns false (and drops the command) when not connected or over the cap.
     */
    fun send(command: String, coalesceKey: String? = null, maxQueued: Int? = null): Boolean {
        if (_state.value.status != ConnectionStatus.Connected) return false
        return outbox.offer(command, coalesceKey, maxQueued)
    }

    /** Forget that the receiver refused a level control, so the user can try it again. */
    fun retryControl(cmd: String) {
        _state.update { it.copy(unavailableControls = it.unavailableControls - cmd) }
        send("${cmd}QSTN", coalesceKey = "${cmd}QSTN") // refresh the value shown
    }

    /** One volume step. Capped so holding a key or button stops promptly on release. */
    fun step(command: String) = send(command, maxQueued = MAX_QUEUED_STEPS)

    /**
     * Select a listening mode directly. The TX-NR525 answers a mode it can't use with an
     * explicit `LMDN/A` (PROTOCOL.md §6.1). Each N/A is matched to the oldest selection that
     * was actually sent, so quick successive taps blame the right mode.
     */
    fun selectListeningMode(code: String) {
        send(Commands.listeningMode(code), coalesceKey = "LMD")
    }

    private suspend fun runSession(host: String, port: Int, id: Long) {
        fun current() = sessionId.get() == id
        var attempt = 0 // failures to reach the receiver at all
        var silentFailures = 0 // connections it accepted but never answered
        while (scope.isActive) {
            val flags = SessionFlags()
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timing.connectTimeoutMs)
                    // connect() ignores cancellation; a superseded session must not touch state.
                    currentCoroutineContext().ensureActive()
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    flags.tcpConnected = true
                    lastRx = System.currentTimeMillis()
                    resetSessionState()
                    if (!current()) return
                    // TCP is up, but the status only becomes Connected once the receiver answers
                    // (see readLoop): a wedged receiver accepts connections and says nothing.
                    // A refusal (e.g. center level) may not hold after the receiver restarts or its
                    // setup changed, so a fresh connection starts with every control enabled.
                    _state.update { it.copy(unavailableControls = emptySet()) }
                    coroutineScope {
                        // Blocking socket reads ignore cancellation; closing the socket unblocks them.
                        launch { try { awaitCancellation() } finally { socket.close() } }
                        launch { readLoop(socket.getInputStream(), id, flags) }
                        launch { writeLoop(socket.getOutputStream()) }
                        launch { watchdog(flags) }
                        launch { formatPoll() }
                        launch {
                            delay(timing.firstReplyTimeoutMs)
                            // Only if nothing at all has arrived; once it has answered, the
                            // watchdog judges silence instead.
                            if (current() && _state.value.status != ConnectionStatus.Connected) markNotResponding()
                        }
                        if (_state.value.status == ConnectionStatus.NotResponding) {
                            // Probe gently: one small query. The full batch (and the 7 KB
                            // profile) only goes out once the receiver answers (readLoop).
                            flags.fullQueryPending.set(true)
                            outbox.offer("PWRQSTN", "PWRQSTN", null)
                        } else {
                            queryAll(includeProfile = true)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // IOException normally; anything else (bad data, bad address) also just reconnects.
                currentCoroutineContext().ensureActive()
                if (e !is IOException) Log.w(TAG, "session error", e)
                Log.i(TAG, "connection to $host:$port ended: $e")
                if (current()) {
                    _state.update {
                        // Stay on "not responding" while connections still get through silently;
                        // if it can't even connect (e.g. unplugged), say that instead.
                        val stillSilent = it.status == ConnectionStatus.NotResponding && flags.tcpConnected
                        val status = if (stillSilent) it.status else ConnectionStatus.Reconnecting
                        it.copy(status = status, lastError = e.message ?: e.javaClass.simpleName)
                    }
                }
            }
            // Only a real reply proves the receiver is healthy; a bare TCP connect doesn't.
            if (flags.answered.get()) {
                attempt = 0
                silentFailures = 0
            }
            // Only a connection that ended in silence counts. One the receiver hangs up on at
            // once (e.g. all its client slots are taken) uses the normal endless backoff.
            if (flags.endedInSilence && !flags.answered.get()) silentFailures++ else if (!flags.answered.get()) silentFailures = 0
            if (silentFailures > timing.maxNotRespondingRetries) {
                if (current()) {
                    Log.i(TAG, "receiver accepted ${silentFailures} connections without answering; pausing retries")
                    _state.update { it.copy(status = ConnectionStatus.NotResponding, retryPaused = true) }
                }
                return
            }
            val wait = if (silentFailures > 0) {
                timing.notRespondingRetryBaseMs shl (silentFailures - 1)
            } else {
                attempt++
                minOf(timing.reconnectBaseMs * attempt, timing.reconnectMaxMs)
            }
            delay(wait)
        }
    }

    private class SessionFlags {
        @Volatile var tcpConnected = false
        @Volatile var endedInSilence = false
        val answered = AtomicBoolean(false)
        val fullQueryPending = AtomicBoolean(false)
    }

    private suspend fun readLoop(input: InputStream, id: Long, flags: SessionFlags) {
        val framer = IscpFramer()
        val buf = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) throw EOFException("Receiver closed the connection")
            val messages = framer.feed(buf, n)
            // Only complete messages count as signs of life; a stuck partial packet must not.
            if (messages.isNotEmpty()) lastRx = System.currentTimeMillis()
            for (msg in messages) {
                if (sessionId.get() != id) return // superseded: don't touch the new session's state
                // The first message of any kind proves the receiver is alive.
                flags.answered.set(true)
                if (_state.value.status != ConnectionStatus.Connected) {
                    // Re-check the session inside the update: disconnect() may have run since.
                    _state.update {
                        if (sessionId.get() != id) it else it.copy(status = ConnectionStatus.Connected, lastError = null, retryPaused = false)
                    }
                }
                // Any IFA reply counts, IFAN/A (no signal) included: it still proves life.
                if (msg.cmd == "IFA") lastFormatReply = System.currentTimeMillis()
                if (flags.fullQueryPending.compareAndSet(true, false)) queryAll(includeProfile = true)
                onMessage(msg)
            }
        }
    }

    private suspend fun writeLoop(output: OutputStream) {
        while (true) {
            val cmd = outbox.take()
            // Record before writing: the reply can be read before write() even returns.
            recordIfModeSelection(cmd)
            output.write(Iscp.encode(cmd))
            output.flush()
            delay(timing.sendSpacingMs)
        }
    }

    /** Polls when the line is quiet and drops the connection if the receiver stops answering. */
    private suspend fun watchdog(flags: SessionFlags) {
        while (true) {
            delay(timing.watchdogTickMs)
            val now = System.currentTimeMillis()
            val quiet = now - lastRx
            if (quiet > timing.dropWhenQuietMs) {
                // Mark first, so the next connection gets the gentle probe, not the full batch.
                markNotResponding()
                flags.endedInSilence = true
                throw IOException("Receiver stopped responding")
            }
            if (quiet > timing.notRespondingAfterMs) markNotResponding()
            // Skip the keep-alive only while format-poll replies are really arriving (a receiver
            // that ignores IFAQSTN would otherwise get no keep-alive at all).
            val formatPollAlive = visible && _state.value.power == true &&
                now - lastFormatReply < timing.formatPollMs + timing.pollWhenQuietMs
            if (!formatPollAlive && quiet > timing.pollWhenQuietMs) outbox.offer("PWRQSTN", "PWRQSTN", null)
        }
    }

    private fun markNotResponding() {
        _state.update {
            if (it.status == ConnectionStatus.Connected || it.status == ConnectionStatus.Connecting ||
                it.status == ConnectionStatus.Reconnecting
            ) {
                it.copy(status = ConnectionStatus.NotResponding, lastError = "Connected, but the receiver isn't answering")
            } else {
                it
            }
        }
    }

    private suspend fun formatPoll() {
        while (true) {
            delay(timing.formatPollMs)
            if (visible && _state.value.power == true) outbox.offer("IFAQSTN", "IFAQSTN", null)
        }
    }

    private fun onMessage(msg: IscpMessage) {
        if (msg.cmd != "NRI") Log.d(TAG, "rx $msg")
        val before = _state.value
        _state.update { it.apply(msg) }
        val after = _state.value

        when (msg.cmd) {
            // Only a real standby → on transition; the first reply after connecting isn't one.
            "PWR" -> if (before.power == false && after.power == true) queryAll(includeProfile = false)
            "SLI" -> if (before.input != null && after.input != before.input) {
                // The signal format (and possibly the mode) changes after an input switch.
                queryLater("LMDQSTN", timing.requeryAfterInputMs)
                queryLater("IFAQSTN", timing.requeryAfterInputMs)
                queryLater("IFAQSTN#2", timing.requeryAfterInputLateMs)
            }
            "LMD" -> {
                answerSentMode(msg.param)
                if (before.listeningMode != null && after.listeningMode != before.listeningMode) {
                    queryLater("IFAQSTN", timing.requeryAfterModeMs)
                }
            }
        }
    }

    // ---- listening-mode answers ---------------------------------------------------------

    private fun recordIfModeSelection(cmd: String) {
        if (cmd.length != 5 || !cmd.startsWith("LMD")) return
        val code = cmd.substring(3)
        if (code.toIntOrNull(16) == null) return
        synchronized(sentModes) { sentModes.addLast(SentMode(code, _state.value.formatKey, System.currentTimeMillis())) }
    }

    private fun answerSentMode(reported: String) {
        val now = System.currentTimeMillis()
        val (rejected, accepted) = synchronized(sentModes) {
            sentModes.removeAll { now - it.sentAt > timing.modeConfirmTimeoutMs }
            when {
                reported == Codec.NA -> sentModes.removeFirstOrNull() to null
                else -> {
                    val i = sentModes.indexOfFirst { it.code.equals(reported, ignoreCase = true) }
                    if (i < 0) {
                        // The receiver picked a different mode than asked (e.g. LMD02 -> LMD80):
                        // that answers the oldest selection, which must not linger to take the
                        // blame for a later N/A. (A knob push can end up here too; then at worst
                        // one refusal goes unlearned, which is better than blaming the wrong mode.)
                        sentModes.removeFirstOrNull()
                        null to null
                    } else {
                        val hit = sentModes[i]
                        repeat(i + 1) { sentModes.removeFirst() } // older ones were superseded
                        null to hit
                    }
                }
            }
        }
        // An unknown format (no IFA yet, no signal) can't be told apart from others; don't learn from it.
        rejected?.takeIf { it.format.isNotEmpty() }?.let { r ->
            Log.i(TAG, "listening mode ${r.code} rejected for format '${r.format}'")
            _state.update { s -> s.copy(rejectedModes = s.rejectedModes + (r.format to (s.rejectedModes[r.format].orEmpty() + r.code))) }
        }
        accepted?.let { a ->
            _state.update { s ->
                val set = s.rejectedModes[a.format] ?: return@update s
                s.copy(rejectedModes = s.rejectedModes + (a.format to (set - a.code)))
            }
        }
    }

    // ---- follow-up queries --------------------------------------------------------------

    private fun queryLater(key: String, delayMs: Long) {
        val cmd = key.substringBefore('#')
        synchronized(delayedQueries) {
            delayedQueries[key]?.cancel()
            delayedQueries[key] = scope.launch {
                delay(delayMs)
                send(cmd, coalesceKey = cmd)
            }
        }
    }

    private fun queryAll(includeProfile: Boolean) {
        if (includeProfile) outbox.offer("NRIQSTN", "NRIQSTN", null)
        INITIAL_QUERIES.forEach { outbox.offer(it, it, null) }
    }

    private data class SentMode(val code: String, val format: String, val sentAt: Long)

    /**
     * FIFO with per-key coalescing (a new command replaces a queued one with the same key)
     * and an optional cap on identical queued commands.
     */
    private class Outbox {
        private val lock = Any()
        private val queue = ArrayDeque<Pair<String?, String>>()
        private val signal = Channel<Unit>(Channel.CONFLATED)

        fun offer(command: String, key: String?, maxQueued: Int?): Boolean {
            synchronized(lock) {
                if (key != null) {
                    val i = queue.indexOfFirst { it.first == key }
                    if (i >= 0) {
                        queue[i] = key to command
                        return true
                    }
                }
                if (maxQueued != null && queue.count { it.second == command } >= maxQueued) return false
                queue.addLast(key to command)
            }
            signal.trySend(Unit)
            return true
        }

        suspend fun take(): String {
            while (true) {
                synchronized(lock) { queue.removeFirstOrNull() }?.let { return it.second }
                signal.receive()
            }
        }

        fun clear() = synchronized(lock) { queue.clear() }
    }

    companion object {
        private const val TAG = "Offkyo"

        /** Enough to buffer quick taps, small enough that a held key stops within ~0.3 s. */
        internal const val MAX_QUEUED_STEPS = 2

        internal val INITIAL_QUERIES = listOf(
            "PWRQSTN", "MVLQSTN", "AMTQSTN", "SLIQSTN", "LMDQSTN", "IFAQSTN",
            "TFRQSTN", "CTLQSTN", "SWLQSTN", "PMBQSTN", "MOTQSTN",
            "CECQSTN", "DIMQSTN", "TUNQSTN", "ZPWQSTN",
        )
    }
}

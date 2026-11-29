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

/**
 * One persistent eISCP TCP connection with automatic reconnect.
 *
 * - A reader frames packets and applies every message to [state].
 * - A writer sends queued commands at least 100 ms apart. Slider commands are coalesced
 *   by key so only the latest value goes out.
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
        /** How long to wait for an `LMD` answer after a direct mode selection. */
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
    )

    private val _state = MutableStateFlow(ReceiverState())
    val state: StateFlow<ReceiverState> = _state.asStateFlow()

    private val outbox = Outbox()
    private var session: Job? = null
    @Volatile private var pendingMode: PendingMode? = null
    @Volatile private var pendingModeJob: Job? = null
    private val delayedQueries = mutableMapOf<String, Job>()

    @Volatile private var lastRx = 0L

    fun connect(host: String, port: Int = Iscp.DEFAULT_PORT) {
        stopSession()
        _state.update { ReceiverState(status = ConnectionStatus.Connecting, host = host, rejectedModes = it.rejectedModes) }
        session = scope.launch(Dispatchers.IO) { runSession(host, port) }
    }

    fun disconnect() {
        stopSession()
        _state.update { it.copy(status = ConnectionStatus.Idle) }
    }

    private fun stopSession() {
        session?.cancel()
        session = null
        outbox.clear()
        clearPendingMode()
    }

    /**
     * Queue a raw command such as `PWR01`. Commands with the same [coalesceKey] replace each other.
     * Returns false (and drops the command) when not connected.
     */
    fun send(command: String, coalesceKey: String? = null): Boolean {
        if (_state.value.status != ConnectionStatus.Connected) return false
        outbox.offer(command, coalesceKey)
        return true
    }

    /**
     * Select a listening mode directly. The TX-NR525 answers a mode it can't use with an
     * explicit `LMDN/A` (PROTOCOL.md §6.1); only that marks the mode as rejected for the
     * current signal format. A timeout or a different code is not evidence of rejection.
     */
    fun selectListeningMode(code: String) {
        if (!send(Commands.listeningMode(code), coalesceKey = "LMD")) return
        pendingMode = PendingMode(code, _state.value.formatKey)
        pendingModeJob?.cancel()
        pendingModeJob = scope.launch {
            delay(timing.modeConfirmTimeoutMs)
            if (pendingMode?.code == code) pendingMode = null
        }
    }

    private fun clearPendingMode() {
        pendingModeJob?.cancel()
        pendingModeJob = null
        pendingMode = null
    }

    private suspend fun runSession(host: String, port: Int) {
        var attempt = 0
        while (scope.isActive) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(host, port), timing.connectTimeoutMs)
                    // connect() ignores cancellation; a superseded session must not touch state.
                    currentCoroutineContext().ensureActive()
                    socket.tcpNoDelay = true
                    socket.keepAlive = true
                    attempt = 0
                    lastRx = System.currentTimeMillis()
                    outbox.clear()
                    _state.update { it.copy(status = ConnectionStatus.Connected, lastError = null) }
                    coroutineScope {
                        // Blocking socket reads ignore cancellation; closing the socket unblocks them.
                        launch { try { awaitCancellation() } finally { socket.close() } }
                        launch { readLoop(socket.getInputStream()) }
                        launch { writeLoop(socket.getOutputStream()) }
                        launch { watchdog() }
                        queryAll(includeProfile = true)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // IOException normally; anything else (bad data, bad address) also just reconnects.
                currentCoroutineContext().ensureActive()
                if (e !is IOException) Log.w(TAG, "session error", e)
                Log.i(TAG, "connection to $host:$port ended: $e")
                _state.update { it.copy(status = ConnectionStatus.Reconnecting, lastError = e.message ?: e.javaClass.simpleName) }
            }
            attempt++
            delay(minOf(timing.reconnectBaseMs * attempt, timing.reconnectMaxMs))
        }
    }

    private suspend fun readLoop(input: InputStream) {
        val framer = IscpFramer()
        val buf = ByteArray(8 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) throw EOFException("Receiver closed the connection")
            lastRx = System.currentTimeMillis()
            for (msg in framer.feed(buf, n)) onMessage(msg)
        }
    }

    private suspend fun writeLoop(output: OutputStream) {
        while (true) {
            val cmd = outbox.take()
            output.write(Iscp.encode(cmd))
            output.flush()
            delay(timing.sendSpacingMs)
        }
    }

    /** Polls when the line is quiet and drops the connection if the receiver stops answering. */
    private suspend fun watchdog() {
        while (true) {
            delay(timing.watchdogTickMs)
            val quiet = System.currentTimeMillis() - lastRx
            if (quiet > timing.dropWhenQuietMs) throw IOException("Receiver stopped responding")
            if (quiet > timing.pollWhenQuietMs) outbox.offer("PWRQSTN", "PWRQSTN")
        }
    }

    private fun onMessage(msg: IscpMessage) {
        if (msg.cmd != "NRI") Log.d(TAG, "rx $msg")
        val before = _state.value
        _state.update { it.apply(msg) }
        val after = _state.value

        when (msg.cmd) {
            "PWR" -> if (after.power == true && before.power != true) queryAll(includeProfile = false)
            "SLI" -> if (after.input != before.input) {
                // The signal format (and possibly the mode) changes after an input switch.
                queryLater("LMDQSTN", timing.requeryAfterInputMs)
                queryLater("IFAQSTN", timing.requeryAfterInputMs)
                queryLater("IFAQSTN#2", timing.requeryAfterInputLateMs)
            }
            "LMD" -> {
                checkPendingMode(msg.param)
                if (after.listeningMode != before.listeningMode) queryLater("IFAQSTN", timing.requeryAfterModeMs)
            }
        }
    }

    private fun checkPendingMode(reported: String) {
        val pending = pendingMode ?: return
        when {
            reported == Codec.NA -> markModeRejected(pending)
            reported.equals(pending.code, ignoreCase = true) -> _state.update { s ->
                val set = s.rejectedModes[pending.format].orEmpty() - pending.code
                s.copy(rejectedModes = s.rejectedModes + (pending.format to set))
            }
            // A different code is an earlier echo or a push; keep waiting for our answer.
            else -> return
        }
        clearPendingMode()
    }

    private fun markModeRejected(p: PendingMode) {
        Log.i(TAG, "listening mode ${p.code} rejected for format '${p.format}'")
        _state.update { s ->
            val set = s.rejectedModes[p.format].orEmpty() + p.code
            s.copy(rejectedModes = s.rejectedModes + (p.format to set))
        }
    }

    private fun queryLater(key: String, delayMs: Long) {
        delayedQueries[key]?.cancel()
        delayedQueries[key] = scope.launch {
            delay(delayMs)
            send(key.substringBefore('#'), coalesceKey = key.substringBefore('#'))
        }
    }

    private fun queryAll(includeProfile: Boolean) {
        if (includeProfile) outbox.offer("NRIQSTN", "NRIQSTN")
        INITIAL_QUERIES.forEach { outbox.offer(it, it) }
    }

    private data class PendingMode(val code: String, val format: String)

    /** FIFO with per-key coalescing: a new command replaces any queued one with the same key. */
    private class Outbox {
        private val lock = Any()
        private val queue = ArrayDeque<Pair<String?, String>>()
        private val signal = Channel<Unit>(Channel.CONFLATED)

        fun offer(command: String, key: String?) {
            synchronized(lock) {
                if (key != null) {
                    val i = queue.indexOfFirst { it.first == key }
                    if (i >= 0) {
                        queue[i] = key to command
                        return
                    }
                }
                queue.addLast(key to command)
            }
            signal.trySend(Unit)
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

        internal val INITIAL_QUERIES = listOf(
            "PWRQSTN", "MVLQSTN", "AMTQSTN", "SLIQSTN", "LMDQSTN", "IFAQSTN",
            "TFRQSTN", "CTLQSTN", "SWLQSTN", "PMBQSTN", "MOTQSTN",
            "CECQSTN", "DIMQSTN", "TUNQSTN", "ZPWQSTN",
        )
    }
}

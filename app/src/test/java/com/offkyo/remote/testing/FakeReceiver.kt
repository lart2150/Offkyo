package com.offkyo.remote.testing

import com.offkyo.remote.protocol.IscpFramer
import com.offkyo.remote.protocol.IscpMessage
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Loads the byte-exact captures from the real TX-NR525 (test resources). */
object Captures {
    fun bytes(name: String): ByteArray =
        requireNotNull(Captures::class.java.getResourceAsStream("/captures/tx-nr525/$name")) { "missing $name" }.readBytes()

    val sessionStandby: ByteArray by lazy { bytes("session_standby.bin") }
    val ecnReply: ByteArray by lazy { bytes("ecn_reply.bin") }

    fun messages(bytes: ByteArray): List<IscpMessage> = IscpFramer().feed(bytes, bytes.size)
}

/** Builds a receiver→app packet: `!1<msg><EOF>\r\n`. */
fun receiverPacket(message: String): ByteArray {
    val body = "!1$message\u001A\r\n".toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(16 + body.size).put("ISCP".toByteArray()).putInt(16).putInt(body.size)
        .put(1).put(byteArrayOf(0, 0, 0)).put(body).array()
}

/**
 * A minimal eISCP receiver on localhost, seeded with the real TX-NR525 capture.
 *
 * - `<CMD>QSTN` gets the current value, or no reply if the receiver never answered it.
 * - Set commands are applied and echoed, like the real unit.
 * - `LMD<code>` echoes the code if the TX-NR525 accepted it in the probe, else `LMDN/A`.
 * - CEC commands (`CTV`, `CDV`) and the OSD/display keys get no reply.
 * - Tests can push unsolicited messages, go [silent], or drop the connection.
 */
class FakeReceiver(seed: ByteArray = Captures.sessionStandby) : Closeable {
    data class Received(val command: String, val atNanos: Long)

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    val received = CopyOnWriteArrayList<Received>()
    val connections = AtomicInteger()
    val connectionTimes = CopyOnWriteArrayList<Long>()

    /** Connections the client ended with a proper TCP close (end of stream, not a reset). */
    val cleanCloses = AtomicInteger()

    /** When true, every new connection is closed right away (e.g. all client slots taken). */
    @Volatile var hangUpOnConnect = false

    /** When true, commands are recorded but never answered. */
    @Volatile var silent = false

    /** `LMD<from>` is answered with `LMD<to>`, like the TX-NR525 answering LMD02 with LMD80. */
    @Volatile var redirectModes: Map<String, String> = emptyMap()

    /** Set commands for these 3-letter codes are refused with `N/A` (queries still answer). */
    @Volatile var refuseSets: Set<String> = emptySet()

    /** Delay before each reply, to make replies overlap later commands. */
    @Volatile var replyDelayMs = 0L

    /** Listening modes the TX-NR525 accepted with an analog 2.0 signal (PROTOCOL.md §6.1). */
    @Volatile var acceptedModes: Set<String> = setOf(
        "00", "01", "03", "05", "06", "08", "09", "0A", "0B", "0C", "0D", "0E", "0F", "13", "80", "81", "82", "83", "86",
    )

    private val values = ConcurrentHashMap<String, String>()
    @Volatile private var client: Socket? = null

    init {
        Captures.messages(seed).forEach { values[it.cmd] = it.param }
        thread(isDaemon = true, name = "fake-receiver-accept") { acceptLoop() }
    }

    fun value(cmd: String): String? = values[cmd]
    fun set(cmd: String, param: String) { values[cmd] = param }

    /** Stop answering `<cmd>QSTN`, like a receiver that doesn't support it. */
    fun forget(cmd: String) { values.remove(cmd) }
    fun commands(): List<String> = received.map { it.command }
    fun count(command: String): Int = received.count { it.command == command }

    /** Unsolicited message, as from the front-panel knob or the IR remote. */
    fun push(message: String) = write(receiverPacket(message))

    /** A real state change on the receiver: later queries return it too, then it's pushed. */
    fun change(message: String) {
        values[message.take(3)] = message.drop(3)
        push(message)
    }
    fun pushRaw(bytes: ByteArray) = write(bytes)

    fun dropConnection() {
        runCatching { client?.close() }
    }

    override fun close() {
        runCatching { server.close() }
        dropConnection()
    }

    private fun acceptLoop() {
        while (!server.isClosed) {
            val s = runCatching { server.accept() }.getOrNull() ?: return
            client = s
            connectionTimes += System.currentTimeMillis()
            connections.incrementAndGet()
            if (hangUpOnConnect) {
                runCatching { s.close() }
                continue
            }
            thread(isDaemon = true, name = "fake-receiver-conn") { serve(s) }
        }
    }

    private fun serve(s: Socket) {
        val framer = IscpFramer()
        val buf = ByteArray(4096)
        runCatching {
            val input = s.getInputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) {
                    cleanCloses.incrementAndGet()
                    break
                }
                framer.feed(buf, n).forEach(::handle)
            }
        }
    }

    private fun handle(msg: IscpMessage) {
        received += Received(msg.toString(), System.nanoTime())
        if (silent) return
        if (replyDelayMs > 0) Thread.sleep(replyDelayMs)
        val (cmd, p) = msg.cmd to msg.param
        when {
            p == "QSTN" -> values[cmd]?.let { reply(cmd, it) }
            cmd in NO_REPLY -> Unit
            cmd in refuseSets -> reply(cmd, "N/A")
            cmd == "LMD" && p in redirectModes -> setAndReply(cmd, redirectModes.getValue(p))
            cmd == "LMD" -> if (p in acceptedModes) setAndReply(cmd, p) else reply(cmd, "N/A")
            cmd == "MVL" && p == "UP" -> setAndReply(cmd, "%02X".format(volume() + 1))
            cmd == "MVL" && p == "DOWN" -> setAndReply(cmd, "%02X".format((volume() - 1).coerceAtLeast(0)))
            cmd == "TFR" -> setAndReply(cmd, mergeTone(values[cmd] ?: "B00T00", p))
            else -> setAndReply(cmd, p)
        }
    }

    private fun volume() = values["MVL"]?.toIntOrNull(16) ?: 0

    /** `TFRB+4` updates the bass half of `B00T00`; the reply always has both. */
    private fun mergeTone(current: String, set: String): String {
        val bass = Regex("B([^T]*)").find(current)?.groupValues?.get(1) ?: "00"
        val treble = Regex("T(.*)").find(current)?.groupValues?.get(1) ?: "00"
        return when (set.firstOrNull()) {
            'B' -> "B${set.drop(1)}T$treble"
            'T' -> "B${bass}T${set.drop(1)}"
            else -> current
        }
    }

    private fun setAndReply(cmd: String, p: String) {
        values[cmd] = p
        reply(cmd, p)
    }

    private fun reply(cmd: String, p: String) = write(receiverPacket(cmd + p))

    @Synchronized
    private fun write(bytes: ByteArray) {
        runCatching { client?.getOutputStream()?.apply { write(bytes); flush() } }
    }

    private companion object {
        val NO_REPLY = setOf("CTV", "CDV", "OSD", "DIF")
    }
}

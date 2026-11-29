package com.offkyo.remote.protocol

import java.nio.ByteBuffer

/** One ISCP message: a 3-letter command plus its parameter, e.g. `MVL` + `28`. */
data class IscpMessage(val cmd: String, val param: String) {
    override fun toString() = cmd + param
}

/** eISCP packet encoding/decoding. See PROTOCOL.md §1.1. */
object Iscp {
    const val DEFAULT_PORT = 60128
    private const val HEADER_SIZE = 16
    private val MAGIC = "ISCP".toByteArray(Charsets.US_ASCII)

    /** Builds a packet for e.g. `PWR01`. The official app terminates with LF. */
    fun encode(message: String, unit: Char = '1'): ByteArray {
        val body = "!$unit$message\n".toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(HEADER_SIZE + body.size)
            .put(MAGIC)
            .putInt(HEADER_SIZE)
            .putInt(body.size)
            .put(1)
            .put(byteArrayOf(0, 0, 0))
            .put(body)
            .array()
    }

    /** Parses a packet payload (`!1MVL28<EOF>\r\n`) into a message. */
    fun parsePayload(payload: ByteArray, offset: Int = 0, length: Int = payload.size): IscpMessage? {
        val s = String(payload, offset, length, Charsets.UTF_8)
            .trimEnd('\u0000', '\n', '\r', '\u001A', '\u0019')
        if (s.length < 5 || s[0] != '!') return null
        val body = s.substring(2)
        return IscpMessage(body.substring(0, 3), body.substring(3))
    }

    /** Parses a complete datagram (header + payload), as received over UDP. */
    fun parsePacket(data: ByteArray, length: Int = data.size): IscpMessage? =
        IscpFramer().feed(data, length).firstOrNull()

    internal fun isMagicAt(buf: ByteArray, i: Int) =
        buf[i] == MAGIC[0] && buf[i + 1] == MAGIC[1] && buf[i + 2] == MAGIC[2] && buf[i + 3] == MAGIC[3]
}

/**
 * Reassembles eISCP packets from a TCP stream. Streams can split or merge packets, so
 * always frame on the header's data size (the discovery reply also has zero padding).
 */
class IscpFramer {
    private var buf = ByteArray(32 * 1024)
    private var len = 0

    fun feed(data: ByteArray, count: Int): List<IscpMessage> {
        ensureCapacity(len + count)
        System.arraycopy(data, 0, buf, len, count)
        len += count

        val out = mutableListOf<IscpMessage>()
        var pos = 0
        while (len - pos >= 16) {
            if (!Iscp.isMagicAt(buf, pos)) {
                // Resync: skip junk up to the next "ISCP".
                pos++
                continue
            }
            val headerSize = readInt(pos + 4)
            val dataSize = readInt(pos + 8)
            // Sanity-check the header before trusting its size: a bogus size would otherwise
            // swallow every real packet after it. The NRI reply (~7 KB) is the largest seen.
            if (headerSize !in 16..64 || dataSize !in 0..MAX_DATA_SIZE || buf[pos + 12].toInt() != 1) {
                pos++
                continue
            }
            // Every ISCP payload starts with '!'; check it as soon as that byte has arrived.
            if (len - pos > headerSize && buf[pos + headerSize] != '!'.code.toByte()) {
                pos++
                continue
            }
            if (len - pos < headerSize + dataSize) break
            Iscp.parsePayload(buf, pos + headerSize, dataSize)?.let(out::add)
            pos += headerSize + dataSize
        }
        if (pos > 0) {
            System.arraycopy(buf, pos, buf, 0, len - pos)
            len -= pos
        }
        return out
    }

    private fun readInt(i: Int): Int =
        ((buf[i].toInt() and 0xFF) shl 24) or ((buf[i + 1].toInt() and 0xFF) shl 16) or
            ((buf[i + 2].toInt() and 0xFF) shl 8) or (buf[i + 3].toInt() and 0xFF)

    private fun ensureCapacity(n: Int) {
        if (n > buf.size) buf = buf.copyOf(maxOf(n, buf.size * 2))
    }

    companion object {
        const val MAX_DATA_SIZE = 64 * 1024
    }
}

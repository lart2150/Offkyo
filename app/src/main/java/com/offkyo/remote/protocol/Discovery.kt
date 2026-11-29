package com.offkyo.remote.protocol

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException

data class DiscoveredReceiver(
    val model: String,
    val host: String,
    val port: Int,
    val area: String,
    val identifier: String,
)

/** UDP broadcast discovery with `!xECNQSTN`. See PROTOCOL.md §2. */
class Discovery(context: Context) {
    private val appContext = context.applicationContext

    fun scan(durationMs: Long = 3_000): Flow<DiscoveredReceiver> = flow {
        val wifi = appContext.getSystemService(WifiManager::class.java)
        val lock = wifi.createMulticastLock("offkyo-discovery").apply {
            setReferenceCounted(false)
            acquire()
        }
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                emitAll(scanOn(socket, broadcastAddresses(), Iscp.DEFAULT_PORT, durationMs))
            }
        } finally {
            lock.release()
        }
    }.flowOn(Dispatchers.IO)

    /** The limited broadcast plus the directed broadcast of the current Wi-Fi subnet. */
    private fun broadcastAddresses(): List<InetAddress> {
        val result = mutableListOf<InetAddress>(InetAddress.getByName("255.255.255.255"))
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val networks = cm.allNetworksCompat()
        for (network in networks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) continue
            val link = cm.getLinkProperties(network) ?: continue
            for (la in link.linkAddresses) {
                val addr = la.address as? Inet4Address ?: continue
                val prefix = la.prefixLength
                if (prefix !in 1..30) continue
                val ip = addr.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                val bcast = ip or ((1 shl (32 - prefix)) - 1)
                result += InetAddress.getByAddress(
                    byteArrayOf((bcast ushr 24).toByte(), (bcast ushr 16).toByte(), (bcast ushr 8).toByte(), bcast.toByte()),
                )
            }
        }
        return result.distinct()
    }

    @Suppress("DEPRECATION")
    private fun ConnectivityManager.allNetworksCompat() = allNetworks.toList()

    companion object {
        /**
         * The Android-independent part of discovery: sends `!xECNQSTN` to each target once a
         * second and emits each receiver that answers, once. Runs on the caller's dispatcher.
         */
        internal fun scanOn(
            socket: DatagramSocket,
            targets: List<InetAddress>,
            port: Int,
            durationMs: Long,
            resendMs: Long = 1_000,
        ): Flow<DiscoveredReceiver> = flow {
            socket.soTimeout = 100
            val query = Iscp.encode("ECNQSTN", 'x')
            val seen = mutableSetOf<String>()
            val buf = ByteArray(1024)
            val deadline = System.currentTimeMillis() + durationMs
            var nextSend = 0L

            while (System.currentTimeMillis() < deadline) {
                currentCoroutineContext().ensureActive()
                val now = System.currentTimeMillis()
                if (now >= nextSend) {
                    for (addr in targets) {
                        runCatching { socket.send(DatagramPacket(query, query.size, addr, port)) }
                    }
                    nextSend = now + resendMs
                }
                val packet = DatagramPacket(buf, buf.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val msg = Iscp.parsePacket(packet.data, packet.length) ?: continue
                if (msg.cmd != "ECN") continue
                val host = packet.address.hostAddress ?: continue
                val found = parseEcn(msg.param, host) ?: continue
                if (seen.add(found.identifier.ifEmpty { host })) emit(found)
            }
        }

        /** `TX-NR525/60128/DX/0009B0D65FFB` */
        fun parseEcn(param: String, host: String): DiscoveredReceiver? {
            val parts = param.split('/')
            if (parts.size < 4) return null
            return DiscoveredReceiver(
                model = parts[0].trim(),
                host = host,
                port = parts[1].trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: Iscp.DEFAULT_PORT,
                area = parts[2].trim(),
                identifier = parts[3].trim(),
            )
        }
    }
}

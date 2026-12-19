/*
 * Files+: finds other LocalSend devices on the networks this device is connected to.
 */

package me.zhanghai.android.files.localsend

import java.io.Closeable
import java.io.IOException
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * @param isReceiving whether this device's server runs, so that others should be told about it.
 * @param onDevice called on a background thread, possibly many times for the same device.
 */
class LocalSendDiscovery(
    private val client: LocalSendClient,
    private val self: LocalSendInfo,
    private val isReceiving: Boolean,
    private val onDevice: (LocalSendDevice) -> Unit
) : Closeable {
    private val group = InetAddress.getByName(LocalSendProtocol.MULTICAST_ADDRESS)
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val executor = Executors.newFixedThreadPool(32)

    @Volatile
    private var isClosed = false
    @Volatile
    private var hasFoundDevice = false
    private var socket: MulticastSocket? = null
    private val joinedInterfaces = mutableSetOf<String>()

    fun start() {
        try {
            socket = MulticastSocket(null).apply {
                // The LocalSend app may be using the port as well.
                reuseAddress = true
                bind(InetSocketAddress(LocalSendProtocol.PORT))
                timeToLive = 1
            }
            Thread(::receive, "LocalSend discovery").apply { isDaemon = true }.start()
        } catch (e: IOException) {
            // Asking every address still works.
            e.printStackTrace()
        }
        for (delay in longArrayOf(0, 500, 2000)) {
            scheduler.schedule(::announce, delay, TimeUnit.MILLISECONDS)
        }
        scheduler.scheduleWithFixedDelay(::announce, 5, 5, TimeUnit.SECONDS)
        if (!isReceiving) {
            // Some networks drop multicast.
            scheduler.schedule({ if (!hasFoundDevice) askAllAddresses() }, 3, TimeUnit.SECONDS)
        }
    }

    fun refresh() {
        scheduler.execute {
            announce()
            askAllAddresses()
        }
    }

    override fun close() {
        isClosed = true
        scheduler.shutdownNow()
        executor.shutdownNow()
        socket?.close()
    }

    private fun announce() {
        val socket = socket ?: return
        for ((networkInterface, _) in getLocalAddresses()) {
            try {
                if (joinedInterfaces.add(networkInterface.name)) {
                    socket.joinGroup(
                        InetSocketAddress(group, LocalSendProtocol.PORT), networkInterface
                    )
                }
            } catch (e: IOException) {
                // Sending may work regardless.
            }
            sendMessage(networkInterface, true)
        }
    }

    @Synchronized
    private fun sendMessage(networkInterface: NetworkInterface, announce: Boolean) {
        val bytes = self.toJson(announce).toString().toByteArray()
        try {
            socket?.networkInterface = networkInterface
            socket?.send(DatagramPacket(bytes, bytes.size, group, LocalSendProtocol.PORT))
        } catch (e: IOException) {
            // No connection on this network.
        }
    }

    private fun receive() {
        val socket = socket!!
        val packet = DatagramPacket(ByteArray(8 * 1024), 8 * 1024)
        while (!isClosed) {
            try {
                packet.length = packet.data.size
                socket.receive(packet)
                val json = LocalSendProtocol.parseJson(packet.data.copyOf(packet.length))
                val info = LocalSendInfo.fromJson(json)
                val address = packet.address
                if (info.fingerprint.equals(self.fingerprint, true) ||
                    !LocalSendServer.isLocalAddress(address)) {
                    continue
                }
                onDeviceFound(LocalSendDevice(address, info))
                if (isReceiving && json.optBoolean("announce", json.optBoolean("announcement"))) {
                    executor.execute { answer(address, info) }
                }
            } catch (e: Exception) {
                if (socket.isClosed) {
                    return
                }
            }
        }
    }

    private fun answer(address: InetAddress, info: LocalSendInfo) {
        try {
            if (!info.isHttps) {
                throw IOException("Not encrypted")
            }
            client.register(address, info.port, self, info.fingerprint)
        } catch (e: Exception) {
            getLocalAddresses().forEach { (networkInterface, _) ->
                sendMessage(networkInterface, false)
            }
        }
    }

    /** Asks the up to 254 neighbours on every network, like LocalSend does. */
    private fun askAllAddresses() {
        for ((_, ownAddress) in getLocalAddresses()) {
            val bytes = ownAddress.address
            for (last in 1..254) {
                if (last == (bytes[3].toInt() and 0xFF)) {
                    continue
                }
                val address = InetAddress.getByAddress(
                    byteArrayOf(bytes[0], bytes[1], bytes[2], last.toByte())
                )
                executor.execute {
                    if (isClosed) {
                        return@execute
                    }
                    try {
                        onDeviceFound(
                            client.register(address, LocalSendProtocol.PORT, self, null, 1500)
                        )
                    } catch (e: Exception) {
                        // Nobody there.
                    }
                }
            }
        }
    }

    private fun onDeviceFound(device: LocalSendDevice) {
        hasFoundDevice = true
        if (!isClosed) {
            onDevice(device)
        }
    }

    companion object {
        // Mobile data and VPNs, where the neighbours are strangers.
        private val FOREIGN_INTERFACES =
            Regex("^(v4-)?(rmnet|ccmni|pdp|ppp|tun|tap|wg|ipsec|clat|dummy|docker|veth|br-).*")

        /** IPv4 addresses on Wi-Fi, this device's own hotspot, Ethernet and USB. */
        fun getLocalAddresses(): List<Pair<NetworkInterface, Inet4Address>> =
            try {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter {
                        it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() &&
                            !FOREIGN_INTERFACES.matches(it.name)
                    }
                    .flatMap { networkInterface ->
                        networkInterface.inetAddresses.toList().filterIsInstance<Inet4Address>()
                            .filter { it.isSiteLocalAddress || it.isLinkLocalAddress }
                            .map { networkInterface to it }
                    }
            } catch (e: IOException) {
                emptyList()
            }
    }
}

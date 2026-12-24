package io.github.aman99dex.relaymesh.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * TCP links between devices on the same network: `"RMv1"`, then frames as `length u16 | bytes`.
 * Peers come from [peers] and, when [discoveryPort] is set, from UDP broadcast beacons.
 *
 * Plain TCP on purpose: this link is as untrusted as any other (ADR 0002). An observer on the LAN
 * learns what a relay learns.
 */
class LanTransport(
    private val port: Int?,
    private val peers: List<InetSocketAddress> = emptyList(),
    private val discoveryPort: Int? = null,
    private val mtu: Int = 1400,
) : Transport {
    private lateinit var events: Transport.Events
    private val open = ConcurrentHashMap.newKeySet<TcpLink>()
    private val discovered = ConcurrentHashMap.newKeySet<Long>()
    private val inbound = Semaphore(MAX_LINKS)
    /** Threads that a beacon started. Beacons are easy to fake, so they get few, and one per address. */
    private val dialing = ConcurrentHashMap.newKeySet<InetAddress>()
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var beacon: DatagramSocket? = null

    /** The port actually bound, when [port] was 0. */
    val boundPort get() = server?.localPort

    override fun start(events: Transport.Events) {
        this.events = events
        running = true
        if (port != null) {
            server = ServerSocket(port).also { s -> daemon("lan-accept") { while (running) serve(s.accept()) } }
        }
        peers.forEach { p ->
            daemon("lan-dial-$p") {
                while (running) {
                    dial(p)
                    Thread.sleep(REDIAL_MS)
                }
            }
        }
        if (discoveryPort != null && server != null) startDiscovery(discoveryPort)
    }

    override fun stop() {
        running = false
        server?.close()
        beacon?.close()
        open.forEach { it.close() }
    }

    private fun serve(socket: Socket) {
        if (!inbound.tryAcquire()) return socket.close()
        daemon("lan-in") { try { TcpLink(socket).run() } finally { inbound.release() } }
    }

    /** Returns when the connection fails or ends. */
    private fun dial(to: InetSocketAddress, onConnected: () -> Unit = {}) {
        val socket = Socket()
        try {
            // Resolve again each time: a peer named by hostname may have a new address after a restart.
            socket.connect(InetSocketAddress(to.hostString, to.port), CONNECT_TIMEOUT_MS)
        } catch (_: IOException) {
            socket.close()
            return
        }
        onConnected()
        TcpLink(socket).run()
    }

    private fun startDiscovery(port: Int) {
        val nonce = SecureRandom().nextLong()
        val socket = DatagramSocket(null).apply { reuseAddress = true; broadcast = true; bind(InetSocketAddress(port)) }
        beacon = socket
        val message = ByteBuffer.allocate(14).put(MAGIC).putLong(nonce).putShort(boundPort!!.toShort()).array()
        daemon("lan-beacon") {
            while (running) {
                // Per interface, because 255.255.255.255 leaves through only one of them.
                for (to in broadcastAddresses()) {
                    try { socket.send(DatagramPacket(message, message.size, to, port)) } catch (_: IOException) { /* interface went down */ }
                }
                Thread.sleep(BEACON_MS)
            }
        }
        daemon("lan-discover") {
            val packet = DatagramPacket(ByteArray(64), 64)
            while (running) {
                packet.length = 64
                socket.receive(packet)
                if (packet.length != message.size) continue
                val b = ByteBuffer.wrap(packet.data)
                if (!ByteArray(4).also(b::get).contentEquals(MAGIC)) continue
                val theirs = b.getLong()
                val peer = InetSocketAddress(packet.address, b.getShort().toInt() and 0xffff)
                // The lower nonce dials, so two devices that hear each other end up with one link.
                if (nonce >= theirs || open.size >= MAX_LINKS || theirs in discovered) continue
                if (dialing.size >= MAX_DIALING || !dialing.add(packet.address)) continue // the next beacon tries again
                discovered += theirs
                daemon("lan-dial-$peer") {
                    try { dial(peer, onConnected = { dialing -= peer.address }) } finally { dialing -= peer.address; discovered -= theirs }
                }
            }
        }
    }

    private fun broadcastAddresses(): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp }.flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }.toList()
    } catch (_: IOException) {
        emptyList()
    }

    private fun daemon(name: String, body: () -> Unit) = thread(name = name, isDaemon = true) {
        try { body() } catch (e: IOException) { if (running) System.err.println("$name stopped: $e") } catch (_: InterruptedException) { }
    }

    private inner class TcpLink(private val socket: Socket) : Link {
        override val mtu get() = this@LanTransport.mtu
        override val peer: String = socket.inetAddress.hostAddress
        private val queue = ArrayBlockingQueue<ByteArray>(QUEUE_FRAMES)

        override fun send(frame: ByteArray) { queue.offer(frame) }
        override fun close() = socket.close()

        fun run() {
            open += this
            var up = false
            val writer = daemon("lan-write") {
                val out = DataOutputStream(socket.getOutputStream().buffered())
                out.write(MAGIC)
                out.flush()
                while (true) {
                    val f = queue.take()
                    out.writeShort(f.size)
                    out.write(f)
                    if (queue.isEmpty()) out.flush()
                }
            }
            try {
                socket.tcpNoDelay = true
                socket.soTimeout = IDLE_TIMEOUT_MS
                val input = DataInputStream(socket.getInputStream().buffered())
                if (!ByteArray(4).also(input::readFully).contentEquals(MAGIC)) return
                up = true
                events.onUp(this)
                while (true) {
                    val size = input.readUnsignedShort()
                    if (size !in 1..MAX_FRAME) return
                    val frame = ByteArray(size).also(input::readFully)
                    // While we wait here, TCP makes the sender wait too.
                    while (!events.onFrame(this, frame)) Thread.sleep(BUSY_MS)
                }
            } catch (_: IOException) {
                // the neighbour left, or was silent for too long
            } finally {
                socket.close()
                writer.interrupt()
                open -= this
                if (up) events.onDown(this)
            }
        }
    }

    private companion object {
        val MAGIC = "RMv1".toByteArray()
        const val MAX_LINKS = 32
        const val MAX_DIALING = 8
        const val BUSY_MS = 5L
        const val MAX_FRAME = Fragments.MAX_PACKET + Fragments.HEADER_SIZE
        const val QUEUE_FRAMES = 1024
        const val CONNECT_TIMEOUT_MS = 3_000
        const val REDIAL_MS = 1_000L
        const val BEACON_MS = 5_000L
        /** Syncs arrive at least every 38 s on a healthy link, so this is three missed ones. */
        const val IDLE_TIMEOUT_MS = 120_000
    }
}

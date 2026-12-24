package io.github.aman99dex.relaymesh.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.io.IOException
import java.nio.ByteBuffer
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real sockets on this machine. */
class LanTransportTest {
    private class Recorder : Transport.Events {
        val ups = LinkedBlockingQueue<Link>()
        val downs = LinkedBlockingQueue<Link>()
        val frames = LinkedBlockingQueue<ByteArray>()
        override fun onUp(link: Link) { ups += link }
        override fun onDown(link: Link) { downs += link }
        override fun onFrame(link: Link, frame: ByteArray) = frames.add(frame)
    }

    private fun freeUdpPort() = DatagramSocket(0).use { it.localPort }
    private fun <T> LinkedBlockingQueue<T>.next() = assertNotNull(poll(15, TimeUnit.SECONDS))

    private val started = ArrayList<Transport>()
    private fun start(t: LanTransport) = Recorder().also { t.start(it); started += t }
    @AfterTest fun stop() = started.forEach { it.stop() }

    @Test fun `frames cross both ways, in order, and a lost link is redialled`() {
        val server = LanTransport(0)
        val s = start(server)
        val c = start(LanTransport(null, listOf(InetSocketAddress("127.0.0.1", server.boundPort!!))))
        val link = s.ups.next()
        repeat(100) { link.send(byteArrayOf(it.toByte())) }
        repeat(100) { assertContentEquals(byteArrayOf(it.toByte()), c.frames.next()) }
        c.ups.next().send(ByteArray(1400) { 7 })
        assertEquals(1400, s.frames.next().size)
        link.close()
        c.downs.next()
        s.ups.next()
    }

    @Test fun `strangers speaking another protocol or claiming huge frames are cut off`() {
        val server = LanTransport(0)
        val s = start(server)
        Socket("127.0.0.1", server.boundPort!!).use {
            it.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".toByteArray())
            assertNull(s.ups.poll(500, TimeUnit.MILLISECONDS))
        }
        Socket("127.0.0.1", server.boundPort!!).use {
            it.getOutputStream().write("RMv1".toByteArray() + byteArrayOf(-1, -1))
            s.ups.next()
            s.downs.next()
        }
        Socket("127.0.0.1", server.boundPort!!).use {
            it.getOutputStream().write("RMv1".toByteArray() + byteArrayOf(0, 0)) // empty frames would cost a sender nothing
            s.ups.next()
            s.downs.next()
        }
    }

    @Test fun `a neighbour that sends faster than we work has to wait`() {
        val release = CountDownLatch(1)
        val server = LanTransport(0)
        val quiet = object : Messenger.Listener {
            override fun onMessage(from: Contact, id: String, text: String, sentAt: Long) = Unit
            override fun onStatus(id: String, status: Status) = Unit
        }
        val busy = MeshNode(Identity.generate(), MemoryStore(), quiet, tap = { release.await() }).apply { add(server) }
        val written = AtomicLong()
        Socket("127.0.0.1", server.boundPort!!).use { socket ->
            val flood = thread(isDaemon = true) {
                val chunk = ByteBuffer.allocate(4 + 1000 * 1002).put("RMv1".toByteArray()).apply { repeat(1000) { putShort(1000); position(position() + 1000) } }.array()
                val out = socket.getOutputStream()
                try {
                    out.write(chunk, 0, 4)
                    while (true) { out.write(chunk, 4, 1000 * 1002); written.addAndGet(1000 * 1002) }
                } catch (_: IOException) { /* the test is over */ }
            }
            Thread.sleep(2_000)
            // Socket buffers take a few MB. Without backpressure this is hundreds.
            assertTrue(written.get() < 30_000_000, "${written.get()} bytes accepted")
            release.countDown()
            busy.stop()
            socket.close()
            flood.join(5_000)
        }
    }

    @Test fun `fake beacons cannot start many threads`() {
        val udp = freeUdpPort()
        start(LanTransport(0, discoveryPort = udp))
        DatagramSocket().use { s ->
            repeat(3_000) { i ->
                val beacon = ByteBuffer.allocate(14).put("RMv1".toByteArray()).putLong(Long.MAX_VALUE - i).putShort(9).array()
                s.send(DatagramPacket(beacon, 14, InetAddress.getByName("127.0.0.1"), udp))
                if (i % 50 == 0) Thread.sleep(5)
            }
        }
        val threads = Thread.getAllStackTraces().keys.count { it.name.startsWith("lan-dial") }
        assertTrue(threads <= 8, "$threads dial threads")
    }

    @Test fun `the store is only used on the mesh thread`() {
        // Android's Room throws when it is used on the main thread, which is where a restarted service begins.
        val here = Thread.currentThread()
        val picky = object : KeyValueStore by MemoryStore() {
            override fun get(table: String, key: String): ByteArray? { check(Thread.currentThread() != here); return null }
        }
        val node = MeshNode(Identity.generate(), picky, object : Messenger.Listener {
            override fun onMessage(from: Contact, id: String, text: String, sentAt: Long) = Unit
            override fun onStatus(id: String, status: Status) = Unit
        })
        assertEquals(0, node.call { contacts().size }.get())
        node.stop()
    }

    @Test fun `two devices on one network find each other and make one link`() {
        val udp = freeUdpPort()
        val a = start(LanTransport(0, discoveryPort = udp))
        val b = start(LanTransport(0, discoveryPort = udp))
        a.ups.next(); b.ups.next()
        assertNull(a.ups.poll(6, TimeUnit.SECONDS)) // one more beacon interval
    }
}

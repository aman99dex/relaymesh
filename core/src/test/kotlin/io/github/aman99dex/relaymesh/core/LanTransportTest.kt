package io.github.aman99dex.relaymesh.core

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Real sockets on this machine. */
class LanTransportTest {
    private class Recorder : Transport.Events {
        val ups = LinkedBlockingQueue<Link>()
        val downs = LinkedBlockingQueue<Link>()
        val frames = LinkedBlockingQueue<ByteArray>()
        override fun onUp(link: Link) { ups += link }
        override fun onDown(link: Link) { downs += link }
        override fun onFrame(link: Link, frame: ByteArray) { frames += frame }
    }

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
    }

    @Test fun `two devices on one network find each other and make one link`() {
        val udp = ServerSocket(0).use { it.localPort }
        val a = start(LanTransport(0, discoveryPort = udp))
        val b = start(LanTransport(0, discoveryPort = udp))
        a.ups.next(); b.ups.next()
        assertNull(a.ups.poll(6, TimeUnit.SECONDS)) // one more beacon interval
    }
}

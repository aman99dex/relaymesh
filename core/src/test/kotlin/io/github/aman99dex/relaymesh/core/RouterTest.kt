package io.github.aman99dex.relaymesh.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Routers wired together in memory with a clock the test controls. Frames arrive 1 ms after they are sent. */
class TestNet(private val config: MeshConfig = MeshConfig()) {
    var now = 1_800_000_000_000L
    val nowSec get() = now / 1000
    val random = Random(7)
    val routers = ArrayList<Router>()
    val got = ArrayList<MutableList<Envelope>>()
    val handlers = HashMap<Int, (Envelope) -> Unit>()
    private val pipes = HashMap<Pair<Int, Int>, Pair<Int, Int>>() // (node, link) -> (node, link)
    private val inFlight = ArrayDeque<Triple<Int, Int, ByteArray>>()
    private var links = 0

    fun node(): Int {
        val i = routers.size
        got += ArrayList<Envelope>()
        routers += Router(config, Random(i), { link, f -> pipes[i to link]?.let { (n, l) -> inFlight += Triple(n, l, f) } }) {
            got[i] += it
            handlers[i]?.invoke(it)
        }
        return i
    }

    fun connect(a: Int, b: Int, mtu: Int = 185): Pair<Int, Int> {
        val la = links++; val lb = links++
        pipes[a to la] = b to lb
        pipes[b to lb] = a to la
        routers[a].linkUp(la, mtu, now)
        routers[b].linkUp(lb, mtu, now)
        return la to lb
    }

    fun disconnect(a: Int, b: Int, l: Pair<Int, Int>) {
        pipes.remove(a to l.first); pipes.remove(b to l.second)
        routers[a].linkDown(l.first); routers[b].linkDown(l.second)
    }

    fun run(ms: Long) {
        val end = now + ms
        while (now < end) {
            now++
            repeat(inFlight.size) { inFlight.removeFirst().let { (n, l, f) -> routers[n].onFrame(l, f, now) } }
            routers.forEach { it.tick(now) }
        }
    }

    fun data(seed: Int = random.nextInt(), ttl: Int = 7, life: Long = 3600) =
        Envelope.data(ttl, nowSec + life, Id(seed.toLong(), 0), Random(seed).nextBytes(512))
}

class RouterTest {
    private fun TestNet.line(n: Int) = List(n) { node() }.also { it.zipWithNext { a, b -> connect(a, b) } }

    @Test fun `message crosses exactly TTL hops`() {
        val net = TestNet()
        net.line(9)
        net.routers[0].originate(net.data(), net.now)
        net.run(120_000) // long enough for several syncs: they must respect the TTL too
        assertEquals(1, net.got[7].size)
        assertEquals(0, net.got[8].size)
    }

    @Test fun `every node sees each message once in a full mesh`() {
        val net = TestNet()
        val nodes = List(8) { net.node() }
        for (a in nodes) for (b in nodes) if (a < b) net.connect(a, b)
        repeat(5) { net.routers[it].originate(net.data(), net.now) }
        net.run(5_000)
        nodes.forEach { n -> assertEquals(if (n < 5) 4 else 5, net.got[n].size, "node $n") }
        assertTrue(net.routers.sumOf { it.stats.suppressed } > 0)
    }

    @Test fun `relay carries a message to a node that was away`() {
        val net = TestNet()
        val (a, b, c) = List(3) { net.node() }
        val ab = net.connect(a, b)
        net.routers[a].originate(net.data(), net.now)
        net.run(1_000)
        net.disconnect(a, b, ab)
        net.run(60_000)
        net.connect(b, c)
        net.run(1_000)
        assertEquals(1, net.got[c].size)
    }

    @Test fun `expired messages are neither kept nor delivered`() {
        val net = TestNet()
        val (a, b, c) = List(3) { net.node() }
        net.connect(a, b)
        net.routers[a].originate(net.data(life = 5), net.now)
        net.run(20_000)
        assertEquals(0, net.routers[b].storedBytes)
        assertEquals(0, net.routers[b].seenCount)
        net.connect(b, c)
        net.run(1_000)
        assertEquals(0, net.got[c].size)
    }

    @Test fun `a receipt purges the message everywhere and blocks its return`() {
        val net = TestNet()
        net.line(4)
        val secret = ByteArray(16) { 3 }
        val e = Envelope.data(7, net.nowSec + 3600, Envelope.tagFor(secret), ByteArray(512))
        net.handlers[3] = { if (it.type == Envelope.DATA) net.routers[3].originate(Envelope.receipt(7, e.expiresAt, secret), net.now) }
        net.routers[0].originate(e, net.now)
        net.run(5_000)
        assertEquals(listOf(Envelope.RECEIPT), net.got[0].map { it.type })
        assertEquals(List(4) { Envelope.receipt(1, e.expiresAt, secret).size }, net.routers.map { it.storedBytes })
        net.run(120_000)
        assertEquals(1, net.got[1].count { it.type == Envelope.DATA })
    }

    @Test fun `setting the clock back does not stall the mesh`() {
        val net = TestNet()
        net.line(3)
        net.run(1_000)
        net.now -= 3_600_000
        net.routers[0].originate(net.data(), net.now)
        net.run(1_000)
        assertEquals(1, net.got[2].size)
    }

    // --- hostile neighbours: `evil` is a raw link into an honest node ---

    private class Evil(val net: TestNet, victim: Int) {
        val v = net.routers[victim]
        val link = 1000
        var no = 0
        init { v.linkUp(link, 512, net.now) }
        fun envelope(e: Envelope) = packet(byteArrayOf(Router.PACKET_ENVELOPE) + e.encode())
        fun packet(p: ByteArray) = Fragments.split(p, no++, 512).forEach { v.onFrame(link, it, net.now) }
    }

    @Test fun `replays and raised TTLs do not start a new flood`() {
        val net = TestNet()
        net.line(3)
        val evil = Evil(net, 1)
        val e = net.data()
        net.routers[0].originate(e, net.now)
        net.run(1_000)
        val sent = net.routers.sumOf { it.stats.envelopesSent }
        repeat(50) { evil.envelope(e.withTtl(255)); net.run(100) }
        assertEquals(1, net.got[2].size)
        assertTrue(net.routers.sumOf { it.stats.envelopesSent } - sent <= 2)
        net.run(3_700_000) // past expiry and out of the seen-cache
        evil.envelope(e.withTtl(255))
        net.run(1_000)
        assertEquals(1, net.got[2].size)
        assertEquals(1, net.routers[1].stats.rejected)
    }

    @Test fun `a TTL above the cap is cut to the cap`() {
        val net = TestNet(MeshConfig(maxTtl = 3))
        net.line(5)
        Evil(net, 0).envelope(net.data(ttl = 255))
        net.run(5_000)
        assertEquals(1, net.got[2].size)
        assertEquals(0, net.got[3].size)
    }

    @Test fun `cutting the TTL does not kill a message that also arrives by an honest path`() {
        val net = TestNet()
        net.line(4)
        val e = net.data()
        Evil(net, 1).envelope(e.withTtl(1)) // wins the race with a dead copy
        net.run(500)
        assertEquals(0, net.got[2].size)
        net.routers[0].originate(e, net.now)
        net.run(2_000)
        assertEquals(1, net.got[3].size)
    }

    @Test fun `garbage cannot take a real message's place in the seen-cache`() {
        val net = TestNet()
        net.line(3)
        val e = net.data()
        // Same header and tag, different payload. With a sender-chosen ID this would block the real one.
        Evil(net, 1).envelope(Envelope.data(7, e.expiresAt, e.tag, ByteArray(512)))
        net.run(500)
        net.routers[0].originate(e, net.now)
        net.run(1_000)
        assertTrue(net.got[2].any { it.id == e.id })
    }

    @Test fun `far-future expiry is rejected`() {
        val net = TestNet()
        net.line(2)
        Evil(net, 0).envelope(net.data(life = 100L * 24 * 3600))
        net.run(500)
        assertEquals(0, net.got[0].size)
        assertEquals(1, net.routers[0].stats.rejected)
    }

    @Test fun `a flooder is rate limited and evicts only its own junk`() {
        val net = TestNet(MeshConfig(storeBytes = 100_000, burstBytes = 1 shl 20))
        net.line(2)
        val evil = Evil(net, 1)
        val honest = net.data()
        net.routers[0].originate(honest, net.now)
        net.run(500)
        repeat(3_000) { evil.envelope(net.data()) }
        val v = net.routers[1]
        assertTrue(v.storedBytes <= 100_000)
        assertTrue(v.stats.rateLimited > 0)
        assertTrue(v.stats.evicted > 0)
        net.node()
        net.connect(1, 2)
        net.run(60_000)
        assertTrue(net.got[2].any { it.id == honest.id })
    }

    @Test fun `made-up receipts cannot fill the memory`() {
        val net = TestNet(MeshConfig(maxSeen = 100, rateBytesPerSec = 1 shl 28, burstBytes = 1 shl 28))
        net.line(2)
        val evil = Evil(net, 1)
        repeat(1_000) { evil.envelope(Envelope.receipt(7, net.nowSec + 3600, net.random.nextBytes(Envelope.SECRET_SIZE))) }
        assertTrue(net.routers[1].seenCount <= 100)
        assertTrue(net.routers[1].receiptCount <= 100)
    }

    @Test fun `asking for a sync again and again does not get everything resent`() {
        val net = TestNet()
        net.line(2)
        repeat(20) { net.routers[0].originate(net.data(), net.now) }
        net.run(60_000)
        val evil = Evil(net, 1)
        val before = net.routers[1].stats.envelopesSent
        repeat(100) { evil.packet(byteArrayOf(Router.PACKET_HAVE)) } // "I have nothing"
        val sent = net.routers[1].stats.envelopesSent - before
        assertTrue(sent <= 20, "sent $sent envelopes")
    }

    @Test fun `random frames never throw`() {
        val net = TestNet(MeshConfig(rateBytesPerSec = 1 shl 28, burstBytes = 1 shl 28))
        net.line(2)
        val evil = Evil(net, 0)
        val r = Random(3)
        repeat(20_000) {
            evil.v.onFrame(evil.link, r.nextBytes(r.nextInt(0, 100)), net.now)
            evil.packet(byteArrayOf(r.nextInt(0, 4).toByte()) + r.nextBytes(r.nextInt(0, 700)))
        }
        assertTrue(evil.v.stats.malformed > 0)
        assertFalse(evil.v.storedBytes > 0)
    }
}

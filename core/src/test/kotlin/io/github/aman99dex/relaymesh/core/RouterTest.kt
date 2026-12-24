package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer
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

    private class Evil(val net: TestNet, victim: Int, val link: Int = 1000, peer: String = "evil") {
        val v = net.routers[victim]
        var no = 0
        init { v.linkUp(link, 512, net.now, peer) }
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

    @Test fun `a flood of tiny receipts pushes out neither our own mail nor that of others`() {
        val net = TestNet(MeshConfig(maxSeen = 1_000))
        net.line(2)
        val away = net.node()
        val own = net.data(life = 20 * 3600)
        val honest = net.data(life = 20 * 3600)
        net.routers[1].originate(own, net.now)
        net.routers[0].originate(honest, net.now)
        net.run(500)
        val evil = Evil(net, 1)
        repeat(60) {
            repeat(60) { evil.envelope(Envelope.receipt(7, net.nowSec + 80_000, net.random.nextBytes(16))) }
            net.run(1_000)
        }
        assertTrue(net.routers[1].stats.evicted > 1_000)
        net.connect(1, away)
        net.run(1_000) // and their mail isn't stuck in line behind the junk either
        assertTrue(net.got[away].any { it.id == own.id })
        assertTrue(net.got[away].any { it.id == honest.id })
    }

    @Test fun `reconnecting does not give a flooder new budgets`() {
        val net = TestNet(MeshConfig(storeBytes = 200_000))
        val r = net.routers[net.node()]
        val friend = Evil(net, 0, link = 1, peer = "friend")
        val honest = List(200) { net.data() }
        honest.forEach { friend.envelope(it); net.run(40) }
        repeat(30) { i ->
            val evil = Evil(net, 0, link = 1000 + i)
            repeat(100) { evil.envelope(net.data()) }
            r.linkDown(evil.link)
        }
        assertTrue(r.stats.rateLimited > 2_000)
        val b = net.node()
        net.connect(0, b)
        net.run(120_000)
        // The friend and the flooder hold about half of the store each, not one thirtieth against twenty-nine.
        val kept = honest.count { h -> net.got[b].any { it.id == h.id } }
        assertTrue(kept >= 150, "$kept")
    }

    /** The contact makes one valid hello and seals it again and again, so each copy is new and calls for an answer. */
    private fun hostileContact(wantReply: Boolean) {
        val net = TestNet(MeshConfig(maxSeen = 1_000))
        val r = net.routers[net.node()]
        val quiet = object : Messenger.Listener {
            override fun onMessage(from: Contact, id: String, text: String, sentAt: Long) = Unit
            override fun onStatus(id: String, status: Status) = Unit
        }
        val bob = Messenger(Identity.generate(), MemoryStore(), { net.now }, { r.originate(it, net.now) }, quiet)
        net.handlers[0] = bob::onEnvelope
        val identity = Identity.generate()
        val store = MemoryStore()
        val mallory = Messenger(identity, store, { net.now }, {}, quiet)
        bob.addContact(ContactCard.decode(mallory.card("Mallory"))!!)
        val bobAsContact = mallory.addContact(ContactCard.decode(bob.card("Bob"))!!)
        val hello = Sessions(identity, store).hello(bobAsContact, wantReply)
        val own = net.data(life = 20 * 3600)
        r.originate(own, net.now)
        val evil = Evil(net, 0)
        repeat(1_600) { evil.envelope(Seal.seal(bobAsContact, identity.publicKey, Seal.HELLO, hello, 1, net.nowSec + 80_000)); net.run(100) }
        evil.v.linkDown(evil.link)
        assertTrue(r.stats.purged > 1_000, "the answers were not sent: ${r.stats}")
        assertTrue(r.seenCount <= 1_000, "${r.seenCount} IDs")
        assertTrue(r.storedBytes < 100_000, "${r.storedBytes} bytes")
        val (x, y) = List(2) { net.node() }
        net.connect(x, 0); net.connect(0, y)
        net.run(1_000)
        val e = net.data()
        net.routers[x].originate(e, net.now)
        net.run(100_000)
        assertTrue(net.got[y].any { it.id == e.id }, "no longer relays for strangers")
        assertTrue(net.got[y].any { it.id == own.id })
    }

    @Test fun `a contact cannot fill the memory with our receipts`() = hostileContact(wantReply = false)
    @Test fun `a contact cannot fill the memory with our hellos`() = hostileContact(wantReply = true)

    @Test fun `reconnecting does not draw sync lists without end`() {
        val net = TestNet()
        val r = net.routers[net.node()]
        repeat(8_000) { r.originate(net.data(it, life = 20 * 3600), net.now) }
        net.run(100)
        val before = r.stats.bytesSent
        repeat(100) { Evil(net, 0, link = 1000 + it).run { v.linkDown(link) } }
        assertTrue(r.stats.bytesSent - before in 50_000..70_000, "${r.stats.bytesSent - before} bytes")
    }

    @Test fun `a receipt does not cost a search through everything we know`() {
        val net = TestNet(MeshConfig(storeBytes = 1 shl 30, rateBytesPerSec = 1 shl 28, burstBytes = 1 shl 28))
        val r = net.routers[net.node()]
        repeat(45_000) { r.originate(net.data(it), net.now) }
        val evil = Evil(net, 0)
        val receipts = List(3_000) { Envelope.receipt(7, net.nowSec + 7200, net.random.nextBytes(16)) }
        val started = System.nanoTime()
        receipts.forEach(evil::envelope)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(ms < 1_000, "$ms ms") // about 20 with an index, several thousand with a scan
    }

    @Test fun `our own mail stays even when it is the largest part and the flooder keeps changing address`() {
        val net = TestNet(MeshConfig(storeBytes = 100_000, maxSeen = 300))
        val r = net.routers[net.node()]
        val own = List(150) { net.data() }
        own.forEach { r.originate(it, net.now) }
        repeat(50) { i -> Evil(net, 0, link = 1000 + i, peer = "address $i").run { repeat(20) { envelope(net.data()) }; v.linkDown(link) } }
        assertTrue(r.stats.evicted > 500)
        val b = net.node()
        net.connect(0, b)
        net.run(120_000)
        assertEquals(150, own.count { o -> net.got[b].any { it.id == o.id } })
    }

    @Test fun `sync finds what is missing among thousands of messages`() {
        for (common in listOf(900, 1_300, 5_000, 12_000)) {
            val net = TestNet()
            val (a, b) = List(2) { net.node() }
            repeat(common) { i -> net.data(i, life = 20 * 3600).let { e -> net.routers.forEach { it.originate(e, net.now) } } }
            val onlyA = List(20) { net.data(-1 - it, life = 20 * 3600) }
            val onlyB = List(20) { net.data(-100 - it, life = 20 * 3600) }
            onlyA.forEach { net.routers[a].originate(it, net.now) }
            onlyB.forEach { net.routers[b].originate(it, net.now) }
            net.run(200)
            net.connect(a, b)
            net.run(600_000)
            assertEquals(onlyA.map { it.id }.toSet(), net.got[b].map { it.id }.toSet(), "$common")
            assertEquals(onlyB.map { it.id }.toSet(), net.got[a].map { it.id }.toSet(), "$common")
            assertEquals(40, net.routers.sumOf { it.stats.envelopesSent }, "$common: nothing is sent that the other side has")
        }
    }

    @Test fun `a node with nothing gets everything from one with thousands`() {
        val net = TestNet()
        val (a, b) = List(2) { net.node() }
        repeat(3_000) { net.routers[a].originate(net.data(it, life = 20 * 3600), net.now) }
        net.connect(a, b)
        net.run(3_000_000)
        assertEquals(3_000, net.got[b].size)
    }

    @Test fun `a dead copy does not block an honest carrier that arrives later`() {
        val net = TestNet()
        val (a, b, c) = List(3) { net.node() }
        val e = net.data()
        net.connect(b, c)
        val evil = Evil(net, b)
        evil.envelope(e.withTtl(1))
        net.run(500)
        evil.envelope(e.withTtl(2)) // uses up the one extra flood
        net.run(500)
        net.routers[a].originate(e, net.now)
        net.run(1_000)
        val d = net.node()
        net.connect(c, d)
        net.connect(a, b) // B already has the ID, but A sees that B's copy can't travel
        net.run(120_000)
        assertEquals(1, net.got[c].size)
        assertEquals(1, net.got[d].size)
        val sent = net.routers.sumOf { it.stats.envelopesSent }
        net.run(300_000)
        assertEquals(sent, net.routers.sumOf { it.stats.envelopesSent }) // and then it is quiet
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
        repeat(200) { net.routers[0].originate(net.data(), net.now) }
        net.run(120_000)
        assertEquals(200, net.got[1].size)
        val before = net.routers[1].stats.bytesSent
        repeat(100) { i ->
            val evil = Evil(net, 1, link = 1000 + i) // reconnecting each time doesn't help
            evil.packet(byteArrayOf(Router.PACKET_HAVE) + ByteBuffer.allocate(16).putLong(Long.MIN_VALUE).putLong(Long.MAX_VALUE).array()) // "I have nothing"
            evil.v.linkDown(evil.link)
        }
        val limit = MeshConfig().syncBatchBytes + 100 * 2_000 // plus our own sync list on each connect
        val sent = net.routers[1].stats.bytesSent - before
        assertTrue(sent in 50_000..limit, "sent $sent bytes")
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

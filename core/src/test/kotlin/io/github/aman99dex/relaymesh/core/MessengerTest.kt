package io.github.aman99dex.relaymesh.core

import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real libsignal sessions over real routers. */
class MessengerTest {
    private class User(val net: TestNet, val name: String, val kv: KeyValueStore = MemoryStore()) : Messenger.Listener {
        val node = net.node()
        val identity = Identity.generate()
        val inbox = ArrayList<String>()
        val status = HashMap<String, Status>()
        val dropped = ArrayList<String>()
        lateinit var m: Messenger

        init { restart() }

        fun restart() {
            m = Messenger(identity, kv, { net.now }, { net.routers[node].originate(it, net.now) }, this)
            net.handlers[node] = m::onEnvelope
            m.start()
        }

        val card get() = ContactCard.decode(m.card(name))!!
        fun add(other: User) = m.addContact(other.card)
        fun send(to: User, text: String) = m.send(to.m.address, text)
        override fun onMessage(from: Contact, id: String, text: String, sentAt: Long) { inbox += "${from.name}: $text" }
        override fun onStatus(id: String, status: Status) { this.status[id] = status }
        override fun onDropped(reason: String) { dropped += reason }
    }

    private val net = TestNet()
    private val alice = User(net, "Alice")
    private val relay = User(net, "Relay")
    private val bob = User(net, "Bob")

    private fun line() { net.connect(alice.node, relay.node); net.connect(relay.node, bob.node) }
    private fun befriend() { alice.add(bob); bob.add(alice); net.run(2_000) }

    @Test fun `two strangers exchange cards and chat through a relay`() {
        line(); befriend()
        val id = alice.send(bob, "hello bob")
        assertEquals(Status.SENT, alice.status[id])
        net.run(2_000)
        assertEquals(listOf("Alice: hello bob"), bob.inbox)
        assertEquals(Status.DELIVERED, alice.status[id])
        bob.send(alice, "hi alice"); alice.send(bob, "second")
        net.run(2_000)
        assertEquals(listOf("Bob: hi alice"), alice.inbox)
        assertEquals(listOf("Alice: hello bob", "Alice: second"), bob.inbox)
        assertTrue(relay.inbox.isEmpty())
    }

    @Test fun `relay never sees plaintext, names or keys`() {
        line(); befriend()
        val secret = "meet at the north gate"
        alice.send(bob, secret)
        net.run(2_000)
        val seen = net.got[relay.node]
        assertTrue(seen.size >= 3)
        val needles = listOf(secret.toByteArray(), "Alice".toByteArray(), alice.identity.publicKey, bob.identity.publicKey, bob.card.signalKey.copyOfRange(1, 33))
        for (e in seen) for (n in needles) assertFalse(String(e.encode(), Charsets.ISO_8859_1).contains(String(n, Charsets.ISO_8859_1)))
    }

    @Test fun `messages written before keys arrive are sent once they do`() {
        val id = run { alice.add(bob); alice.send(bob, "early") }
        assertEquals(Status.QUEUED, alice.status[id])
        line()
        net.run(2_000)
        assertEquals(Status.QUEUED, alice.status[id]) // Bob ignores strangers
        bob.add(alice)
        net.run(2_000)
        assertEquals(listOf("Alice: early"), bob.inbox)
        assertEquals(Status.DELIVERED, alice.status[id])
    }

    @Test fun `both sides writing first at the same moment works`() {
        line(); befriend()
        repeat(3) { alice.send(bob, "a$it"); bob.send(alice, "b$it") }
        net.run(2_000)
        assertEquals(setOf("Alice: a0", "Alice: a1", "Alice: a2"), bob.inbox.toSet())
        assertEquals(setOf("Bob: b0", "Bob: b1", "Bob: b2"), alice.inbox.toSet())
        assertTrue((alice.status + bob.status).values.all { it == Status.DELIVERED })
    }

    @Test fun `sessions and unsent mail survive a restart`() {
        line(); befriend()
        val dir = File.createTempFile("relaymesh", "").also { it.delete() }
        val carol = User(net, "Carol", FileStore(File(dir, "state")))
        val link = net.connect(relay.node, carol.node)
        alice.add(carol); carol.add(alice); net.run(2_000)
        net.disconnect(relay.node, carol.node, link)
        carol.send(alice, "written offline")
        // A new process: same file, new router with nothing in memory.
        val reborn = User(net, "Carol", FileStore(File(dir, "state")))
        val m = Messenger(carol.identity, reborn.kv, { net.now }, { net.routers[reborn.node].originate(it, net.now) }, reborn)
        net.handlers[reborn.node] = m::onEnvelope
        m.start()
        net.connect(relay.node, reborn.node)
        net.run(2_000)
        assertEquals(listOf("Carol: written offline"), alice.inbox)
        assertTrue(reborn.status.values.all { it == Status.DELIVERED })
        dir.deleteRecursively()
    }

    @Test fun `an expired envelope is re-encrypted and shown once`() {
        befriend() // no links yet, so everything waits
        alice.send(bob, "patient")
        repeat(2) { net.now += 25 * 3600_000L; alice.m.tick(); bob.m.tick() }
        line()
        repeat(4) { net.run(2_000); alice.m.tick(); bob.m.tick() }
        assertEquals(listOf("Alice: patient"), bob.inbox)
        assertTrue(alice.status.values.all { it == Status.DELIVERED })
    }

    @Test fun `gives up after a week and says so`() {
        alice.add(bob)
        val id = alice.send(bob, "nobody home")
        net.now += Messenger.GIVE_UP_MS + 1
        alice.m.tick()
        assertEquals(Status.FAILED, alice.status[id])
    }

    @Test fun `a replay after the router forgot it is not shown twice but is acknowledged again`() {
        line(); befriend()
        alice.send(bob, "once")
        net.run(2_000)
        val e = net.got[bob.node].last { it.type == Envelope.DATA }
        val receipts = ArrayList<Envelope>()
        val m = Messenger(bob.identity, bob.kv, { net.now }, { receipts += it }, bob)
        repeat(3) { m.onEnvelope(e) }
        assertEquals(listOf("Alice: once"), bob.inbox)
        assertEquals(List(3) { e.tag }, receipts.map { it.tag })
    }

    @Test fun `tampered envelopes are ignored and leave the session intact`() {
        line(); befriend()
        alice.send(bob, "one")
        net.run(2_000)
        val e = net.got[bob.node].last { it.type == Envelope.DATA }
        for (i in 0 until e.payload.size step 37) {
            bob.m.onEnvelope(Envelope.data(7, e.expiresAt, e.tag, e.payload.copyOf().also { it[i] = (it[i] + 1).toByte() }))
        }
        bob.m.onEnvelope(Envelope.data(7, e.expiresAt + 1, e.tag, e.payload)) // the header is authenticated too
        assertEquals(1, bob.inbox.size)
        alice.send(bob, "two"); net.run(2_000)
        assertEquals("Alice: two", bob.inbox.last())
    }

    @Test fun `a contact cannot impersonate another contact`() {
        line(); befriend()
        val mallory = User(net, "Mallory")
        net.connect(relay.node, mallory.node)
        mallory.add(bob); bob.add(mallory); net.run(2_000)
        // Mallory seals validly to Bob but names Alice as the sender, with junk and with her own hello.
        val bobAsContact = Contact(bob.m.address, "Bob", bob.card.signalKey)
        val hello = Sessions(mallory.identity, mallory.kv).hello(bobAsContact, true)
        for ((kind, body) in listOf(Seal.HELLO to hello, Seal.HELLO to ByteArray(10), Seal.MESSAGE to Random(1).nextBytes(200), Seal.PREKEY_MESSAGE to Random(1).nextBytes(200))) {
            val before = bob.dropped.size
            bob.m.onEnvelope(Seal.seal(bobAsContact, alice.identity.publicKey, kind, body, 7, net.nowSec + 100))
            assertEquals(before + 1, bob.dropped.size, "kind $kind")
        }
        assertTrue(bob.inbox.isEmpty())
        alice.send(bob, "still me"); net.run(2_000)
        assertEquals(listOf("Alice: still me"), bob.inbox)
    }

    @Test fun `prekeys are used once and then deleted`() {
        line(); befriend()
        alice.send(bob, "x"); net.run(2_000)
        assertTrue(bob.kv.entries("prekey").isEmpty())
        assertTrue(bob.kv.entries("kyberprekey").isEmpty())
        assertTrue(bob.kv.entries("signedprekey").isEmpty())
    }

    @Test fun `text limits hold for first and later messages`() {
        line(); befriend()
        assertFailsWith<IllegalArgumentException> { alice.send(bob, "x".repeat(Messenger.MAX_TEXT + 1)) }
        val long = "é".repeat(Messenger.MAX_TEXT / 2)
        alice.send(bob, long); net.run(2_000)
        alice.send(bob, long); alice.send(bob, "short"); net.run(2_000)
        assertEquals(listOf("Alice: $long", "Alice: $long", "Alice: short"), bob.inbox)
    }

    @Test fun `short texts of different length look the same on the wire`() {
        line(); befriend()
        alice.send(bob, "warm up"); net.run(2_000); bob.send(alice, "ok"); net.run(2_000)
        val sizes = listOf(1, 20, 100).map { n -> alice.send(bob, "x".repeat(n)); net.run(2_000); net.got[relay.node].last { it.type == Envelope.DATA }.size }
        assertEquals(1, sizes.toSet().size, "$sizes")
    }

    @Test fun `failed transaction rolls back`() {
        val s = MemoryStore().apply { put("t", "k", byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { s.transaction { s.put("t", "k", byteArrayOf(2)); s.put("u", "n", byteArrayOf(3)); error("boom") } }
        assertContentEquals(byteArrayOf(1), s.get("t", "k"))
        assertNull(s.get("u", "n"))
    }
}

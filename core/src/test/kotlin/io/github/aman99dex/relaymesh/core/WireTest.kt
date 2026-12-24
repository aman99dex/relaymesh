package io.github.aman99dex.relaymesh.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Decoders face bytes from strangers. Seeds are fixed, so a failure here is reproducible. */
class WireTest {
    private val rnd = Random(1)
    private fun data(ttl: Int = 7) = Envelope.data(ttl, 1_800_000_000, Id(1, 2), rnd.nextBytes(512))

    @Test fun `envelope round-trips and its id ignores the TTL`() {
        for (size in Envelope.BUCKETS) {
            val e = Envelope.data(7, 4_000_000_000, Id(-1, 5), rnd.nextBytes(size)) // expiry above 2^31: u32, not i32
            val d = Envelope.decode(e.withTtl(3).encode())!!
            assertEquals(3, d.ttl)
            assertEquals(4_000_000_000, d.expiresAt)
            assertEquals(e.id, d.id)
            assertContentEquals(e.payload, d.payload)
        }
    }

    @Test fun `changing any byte except the TTL changes the id or is rejected`() {
        val e = data()
        val bytes = e.encode()
        for (i in bytes.indices) if (i != 2) {
            val d = Envelope.decode(bytes.copyOf().also { it[i] = (it[i] + 1).toByte() })
            if (d != null) assertNotEquals(e.id, d.id, "byte $i")
        }
    }

    @Test fun `forged receipt is rejected`() {
        val good = Envelope.receipt(7, 1_800_000_000, ByteArray(16) { 9 }).encode()
        assertTrue(Envelope.decode(good) != null)
        assertNull(Envelope.decode(good.also { it[it.size - 1] = 0 }))
    }

    @Test fun `unpadded payloads and zero TTL are rejected`() {
        assertNull(Envelope.decode(data().encode().copyOf(300)))
        assertNull(Envelope.decode(data().encode().also { it[2] = 0 }))
    }

    @Test fun `envelope decoder survives random and mutated input`() {
        repeat(20_000) {
            Envelope.decode(rnd.nextBytes(rnd.nextInt(0, 600)))
            val b = data().encode()
            repeat(rnd.nextInt(1, 5)) { b[rnd.nextInt(b.size)] = rnd.nextInt().toByte() }
            Envelope.decode(b)?.let { assertContentEquals(b, it.encode()) } // whatever is accepted is canonical
        }
    }

    @Test fun `fragments reassemble in any order at any MTU`() {
        repeat(500) {
            val packet = rnd.nextBytes(rnd.nextInt(1, Fragments.MAX_PACKET + 1))
            val mtu = rnd.nextInt(Fragments.MIN_MTU, 1500)
            val frames = Fragments.split(packet, rnd.nextInt(), mtu)
            assertTrue(frames.all { it.size <= mtu })
            val r = Reassembler()
            val got = (frames + frames.random(rnd)).shuffled(rnd).mapNotNull { r.add(it, 0) }
            assertContentEquals(packet, got.first())
        }
    }

    @Test fun `reassembler memory stays bounded under a fragment bomb`() {
        val r = Reassembler()
        repeat(50_000) {
            r.add(byteArrayOf(rnd.nextInt().toByte(), rnd.nextInt().toByte(), rnd.nextInt().toByte(), -1) + rnd.nextBytes(rnd.nextInt(0, 2000)), 0)
            assertTrue(r.bufferedBytes <= Reassembler.MAX_PARTIAL * Fragments.MAX_PACKET)
        }
    }

    @Test fun `half a packet is forgotten after the timeout`() {
        val r = Reassembler()
        val (a, b) = Fragments.split(ByteArray(100), 1, 64)
        assertNull(r.add(a, 0))
        assertNull(r.add(b, Reassembler.TIMEOUT_MS + 1))
        assertEquals(b.size - Fragments.HEADER_SIZE, r.bufferedBytes)
    }

    @Test fun `card decoder survives mutated input`() {
        val id = Identity.generate()
        val card = ContactCard("Aman", id.publicKey, ByteArray(33) { 5 }).encode(id)
        repeat(2_000) {
            val c = card.toCharArray().also { it[rnd.nextInt(12, it.size)] = rnd.nextInt(33, 127).toChar() }
            // Base64 has spare bits in its last character, so a changed string can still be the same card.
            ContactCard.decode(String(c))?.let { d -> assertContentEquals(id.publicKey, d.publicKey) }
        }
    }
}

package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer
import java.security.MessageDigest

/** 128 bits of a SHA-256, used as a map key. */
data class Id(val hi: Long, val lo: Long) : Comparable<Id> {
    override fun compareTo(other: Id) = compareValuesBy(this, other, Id::hi, Id::lo)
    override fun toString() = "%016x%016x".format(hi, lo)

    companion object {
        fun of(b: ByteBuffer) = Id(b.getLong(), b.getLong())
        fun hash(vararg parts: ByteArray): Id {
            val md = MessageDigest.getInstance("SHA-256")
            parts.forEach(md::update)
            return of(ByteBuffer.wrap(md.digest()))
        }
    }
}

/**
 * The only thing relays ever see. Wire format, big endian:
 *
 * ```
 * version u8 | type u8 | ttl u8 | expiresAt u32 (unix seconds) | tag 16 | payload
 * ```
 *
 * - There is no ID field. [id] is a hash of everything except the TTL, so a hostile relay cannot
 *   race garbage ahead of a real message under the same ID and have honest nodes drop the real one.
 * - There is no sender or recipient field. Recipients recognise their mail by being able to open it.
 * - [tag] is a commitment to a 16-byte secret inside the sealed payload. Publishing that secret is
 *   the delivery receipt: any relay can check it, and only someone who opened the message can make it.
 */
class Envelope private constructor(
    val type: Int,
    val ttl: Int,
    val expiresAt: Long,
    val tag: Id,
    val payload: ByteArray,
) {
    /** Everything the sender commits to. The TTL is left out because every relay changes it. */
    val header: ByteArray = header(type, expiresAt, tag)
    val id: Id = Id.hash(header, payload)
    val size get() = HEADER_SIZE + payload.size

    fun withTtl(ttl: Int) = Envelope(type, ttl, expiresAt, tag, payload)

    fun encode(): ByteArray = ByteBuffer.allocate(size)
        .put(VERSION.toByte()).put(type.toByte()).put(ttl.toByte())
        .putInt(expiresAt.toInt()).putLong(tag.hi).putLong(tag.lo).put(payload).array()

    companion object {
        const val VERSION = 1
        const val DATA = 1
        const val RECEIPT = 2
        const val HEADER_SIZE = 23
        const val SECRET_SIZE = 16

        /** A payload is always exactly one of these sizes, so its length says little about the text inside. */
        val BUCKETS = intArrayOf(512, 1024, 2048, 4096)

        fun header(type: Int, expiresAt: Long, tag: Id): ByteArray = ByteBuffer.allocate(HEADER_SIZE - 1)
            .put(VERSION.toByte()).put(type.toByte()).putInt(expiresAt.toInt()).putLong(tag.hi).putLong(tag.lo).array()

        fun tagFor(secret: ByteArray) = Id.hash("relaymesh-receipt-v1".toByteArray(), secret)

        fun data(ttl: Int, expiresAt: Long, tag: Id, payload: ByteArray): Envelope {
            require(payload.size in BUCKETS) { "payload must be padded to a bucket" }
            return Envelope(DATA, ttl, expiresAt, tag, payload)
        }

        fun receipt(ttl: Int, expiresAt: Long, secret: ByteArray): Envelope {
            require(secret.size == SECRET_SIZE)
            return Envelope(RECEIPT, ttl, expiresAt, tagFor(secret), secret)
        }

        /** Returns null for anything malformed, including a receipt whose secret doesn't match its tag. */
        fun decode(bytes: ByteArray): Envelope? {
            if (bytes.size < HEADER_SIZE) return null
            val b = ByteBuffer.wrap(bytes)
            if (b.get().toInt() != VERSION) return null
            val type = b.get().toInt()
            val ttl = b.get().toInt() and 0xff
            val expiresAt = b.getInt().toLong() and 0xffffffffL
            val tag = Id.of(b)
            val payload = ByteArray(b.remaining()).also(b::get)
            val ok = ttl > 0 && when (type) {
                DATA -> payload.size in BUCKETS
                RECEIPT -> payload.size == SECRET_SIZE && tagFor(payload) == tag
                else -> false
            }
            return if (ok) Envelope(type, ttl, expiresAt, tag, payload) else null
        }
    }
}

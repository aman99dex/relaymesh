package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer

/**
 * Splits packets to fit one link's MTU: `packetNo u16 | index u8 | count u8 | data`.
 *
 * Fragments live for one hop. Every relay reassembles before forwarding, because the next link may
 * have a different MTU and because a relay must see the whole envelope to deduplicate it.
 */
object Fragments {
    const val HEADER_SIZE = 4
    const val MIN_MTU = 64
    const val MAX_PACKET = 8192

    fun split(packet: ByteArray, packetNo: Int, mtu: Int): List<ByteArray> {
        require(mtu >= MIN_MTU && packet.size in 1..MAX_PACKET)
        val chunk = mtu - HEADER_SIZE
        val count = (packet.size + chunk - 1) / chunk
        return List(count) { i ->
            val from = i * chunk
            val len = minOf(chunk, packet.size - from)
            ByteBuffer.allocate(HEADER_SIZE + len)
                .putShort(packetNo.toShort()).put(i.toByte()).put(count.toByte()).put(packet, from, len).array()
        }
    }
}

/**
 * One per neighbour, so a hostile neighbour can only fill its own slots. Memory is bounded by
 * [MAX_PARTIAL] × [Fragments.MAX_PACKET]: nothing is allocated from a length the sender merely claims.
 */
class Reassembler {
    private class Partial(count: Int, val startedAt: Long) {
        val parts = arrayOfNulls<ByteArray>(count)
        var missing = count
        var bytes = 0
    }

    private val partials = LinkedHashMap<Int, Partial>()
    val bufferedBytes get() = partials.values.sumOf { it.bytes }

    /** Returns the packet once its last fragment arrives. Malformed frames are ignored. */
    fun add(frame: ByteArray, now: Long): ByteArray? {
        if (frame.size <= Fragments.HEADER_SIZE) return null
        val b = ByteBuffer.wrap(frame)
        val no = b.getShort().toInt()
        val index = b.get().toInt() and 0xff
        val count = b.get().toInt() and 0xff
        if (index >= count) return null
        partials.values.removeIf { now - it.startedAt > TIMEOUT_MS }

        val p = partials[no]?.takeIf { it.parts.size == count }
            ?: Partial(count, now).also {
                partials.remove(no)
                if (partials.size >= MAX_PARTIAL) partials.remove(partials.keys.first())
                partials[no] = it
            }
        if (p.parts[index] != null) return null // first copy wins
        val data = ByteArray(b.remaining()).also(b::get)
        if (p.bytes + data.size > Fragments.MAX_PACKET) {
            partials.remove(no)
            return null
        }
        p.parts[index] = data
        p.bytes += data.size
        if (--p.missing > 0) return null
        partials.remove(no)
        return ByteBuffer.allocate(p.bytes).apply { p.parts.forEach { put(it!!) } }.array()
    }

    companion object {
        const val MAX_PARTIAL = 8
        const val TIMEOUT_MS = 30_000L
    }
}

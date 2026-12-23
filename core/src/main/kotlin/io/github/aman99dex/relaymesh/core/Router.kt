package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.random.Random

/** The defaults are what the app and the CLI run. The simulator turns parts off to measure what each one buys. */
data class MeshConfig(
    val maxTtl: Int = 7,
    /** A relay waits a random time up to this before forwarding, listening for copies from others. */
    val jitterMs: Long = 100,
    /** Hearing this many copies while waiting cancels the forward: the neighbourhood is already covered. */
    val suppressAfter: Int = 3,
    /** A relay forwards to at most this many random neighbours that may lack the message. Syncs reach the rest. */
    val fanout: Int = 5,
    /** Keep envelopes until they expire and offer them to neighbours that lack them. */
    val storeAndForward: Boolean = true,
    val storeBytes: Int = 4 shl 20,
    val syncIntervalMs: Long = 30_000,
    /** How much one sync may push. Must stay well below [burstBytes] or honest peers get rate limited. */
    val syncBatchBytes: Int = 64 shl 10,
    val rateBytesPerSec: Int = 32 shl 10,
    val burstBytes: Int = 256 shl 10,
    val maxLifetimeSec: Long = 24 * 3600,
    val maxSeen: Int = 50_000,
)

/**
 * TTL flooding with deduplication, plus store-and-forward by anti-entropy: on contact, and every
 * [MeshConfig.syncIntervalMs] after that, neighbours swap lists of the envelope IDs they have seen
 * and push whatever the other side lacks (epidemic routing, Vahdat & Becker 2000).
 *
 * Has no threads, sockets or clock. The caller feeds in frames and the time and calls [tick] at
 * [nextDeadline], so the same code runs in the app and in a deterministic simulator. Not thread-safe.
 */
class Router(
    private val config: MeshConfig,
    private val random: Random,
    private val send: (link: Int, frame: ByteArray) -> Unit,
    /** Called once for every new envelope. A relay can't tell whose it is, so the layer above tries to open it. */
    private val onEnvelope: (Envelope) -> Unit,
) {
    class Stats {
        var envelopesSent = 0L; var bytesSent = 0L; var duplicates = 0L; var suppressed = 0L
        var rateLimited = 0L; var malformed = 0L; var rejected = 0L; var evicted = 0L; var purged = 0L
        override fun toString() = "sent=$envelopesSent bytes=$bytesSent dup=$duplicates suppressed=$suppressed " +
            "rateLimited=$rateLimited malformed=$malformed rejected=$rejected evicted=$evicted purged=$purged"
    }

    private class Neighbour(val link: Int, val mtu: Int, var tokens: Double, var refilledAt: Long) {
        val reassembler = Reassembler()
        var packetNo = 0
        var answeredHaveAt: Long? = null
    }

    private class Seen(val expiresAt: Long, val source: Int, var ttl: Int) {
        /** Null once the envelope has left the store. The ID stays, to recognise replays until expiry. */
        var stored: Envelope? = null
        val holders = HashSet<Int>()
        var copies = 1
        var forwardPending = false
        var reforwarded = false
    }

    private class Timer(val at: Long, val seq: Long, val run: (Long) -> Unit)

    val stats = Stats()
    private val neighbours = LinkedHashMap<Int, Neighbour>()
    private val seen = LinkedHashMap<Id, Seen>()
    private val delivered = LinkedHashMap<Id, Long>() // receipt tag -> expiry
    private val timers = PriorityQueue<Timer>(compareBy<Timer>({ it.at }, { it.seq }))
    private var timerSeq = 0L
    private var nextSweep = 0L
    private var lastTick = 0L
    var storedBytes = 0
        private set

    val links: Set<Int> get() = neighbours.keys
    val seenCount get() = seen.size
    internal val receiptCount get() = delivered.size
    val nextDeadline: Long? get() = timers.peek()?.at

    fun linkUp(link: Int, mtu: Int, now: Long) {
        require(mtu >= Fragments.MIN_MTU) { "MTU $mtu is too small" }
        neighbours[link] = Neighbour(link, mtu, config.burstBytes.toDouble(), now)
        if (config.storeAndForward) sync(link, now)
    }

    fun linkDown(link: Int) { neighbours.remove(link) }

    /** Hands our own envelope to the mesh. Doing it twice (say, after a restart) is harmless. */
    fun originate(e: Envelope, now: Long) {
        if (e.id !in seen) accept(e, LOCAL, now)
    }

    fun onFrame(link: Int, frame: ByteArray, now: Long) {
        val n = neighbours[link] ?: return
        if (!charge(n, frame.size, now)) return
        val packet = n.reassembler.add(frame, now) ?: return
        val body = packet.copyOfRange(1, packet.size)
        when (packet[0]) {
            PACKET_ENVELOPE -> {
                // A flat extra charge, so that tiny envelopes can't churn the seen-cache cheaply.
                if (!charge(n, ENVELOPE_COST, now)) return
                val e = Envelope.decode(body)
                if (e == null) stats.malformed++ else receive(n, e, now)
            }
            PACKET_HAVE -> if (config.storeAndForward) onHave(n, body, now)
            else -> stats.malformed++
        }
    }

    fun tick(now: Long) {
        // Someone corrected the phone's clock. Without this, forwards and syncs would wait for the old time to come round again.
        if (now < lastTick) {
            val moved = timers.map { Timer(it.at + now - lastTick, it.seq, it.run) }
            timers.clear()
            timers += moved
            nextSweep = now
        }
        lastTick = now
        while (true) {
            val t = timers.peek()?.takeIf { it.at <= now } ?: break
            timers.poll()
            t.run(now)
        }
        if (now >= nextSweep) {
            nextSweep = now + SWEEP_MS
            val nowSec = now / 1000
            seen.entries.removeIf { (_, s) -> (s.expiresAt <= nowSec).also { if (it) unstore(s) } }
            delivered.values.removeIf { it <= nowSec }
        }
    }

    /**
     * Caps the CPU and memory one neighbour can use. It does not stop junk from crowding a slow radio:
     * that needs less than this allows, and nothing tells a relay which envelopes are junk.
     */
    private fun charge(n: Neighbour, cost: Int, now: Long): Boolean {
        n.tokens = minOf(config.burstBytes.toDouble(), n.tokens + maxOf(0, now - n.refilledAt) * config.rateBytesPerSec / 1000.0)
        n.refilledAt = now
        if (n.tokens < cost) { stats.rateLimited++; return false }
        n.tokens -= cost
        return true
    }

    private fun receive(n: Neighbour, received: Envelope, now: Long) {
        val nowSec = now / 1000
        if (received.expiresAt <= nowSec || received.expiresAt > nowSec + config.maxLifetimeSec + CLOCK_SKEW_SEC) {
            stats.rejected++
            return
        }
        val ttl = minOf(received.ttl, config.maxTtl) // a relay that raises the TTL gains nothing past the cap
        val s = seen[received.id]
        if (s == null) {
            accept(received.withTtl(ttl), n.link, now)
            return
        }
        stats.duplicates++
        s.holders += n.link
        s.copies++
        if (s.forwardPending) {
            s.ttl = maxOf(s.ttl, ttl)
        } else if (ttl > s.ttl && !s.reforwarded) {
            // The first copy took a detour, or a hostile relay cut its TTL to kill the message here.
            // Once per envelope, or feeding us rising TTLs would buy an attacker extra sends.
            s.reforwarded = true
            s.ttl = ttl
            s.copies = 1
            s.stored?.let { scheduleForward(it, s, now) }
        }
    }

    private fun accept(e: Envelope, source: Int, now: Long) {
        val s = Seen(e.expiresAt, source, e.ttl)
        s.holders += source
        seen[e.id] = s
        if (seen.size > config.maxSeen) seen.entries.iterator().run { unstore(next().value); remove() }

        if (e.type == Envelope.RECEIPT) {
            if (delivered.put(e.tag, e.expiresAt) == null) purge(e.tag)
            if (delivered.size > config.maxSeen) delivered.remove(delivered.keys.first())
        } else if (e.tag in delivered) {
            return // already at its destination; carrying it further is wasted airtime
        }
        s.stored = e
        storedBytes += e.size
        if (source != LOCAL) onEnvelope(e)
        // onEnvelope may have answered with a receipt, which purges this envelope again.
        if (s.stored != null) scheduleForward(e, s, now)
        if (storedBytes > config.storeBytes) evict()
    }

    private fun scheduleForward(e: Envelope, s: Seen, now: Long) {
        if (s.source != LOCAL && s.ttl <= 1) return dropUnlessStoring(s)
        s.forwardPending = true
        val delay = if (s.source == LOCAL || config.jitterMs == 0L) 0 else random.nextLong(config.jitterMs)
        at(now + delay) {
            s.forwardPending = false
            when {
                s.stored == null -> Unit // delivered or evicted while we waited
                s.copies >= config.suppressAfter -> stats.suppressed++
                else -> {
                    val lacking = neighbours.values.filter { it.link !in s.holders }
                    val to = if (s.source == LOCAL || lacking.size <= config.fanout) lacking else lacking.shuffled(random).take(config.fanout)
                    to.forEach { sendEnvelope(it, e, s) }
                }
            }
            dropUnlessStoring(s)
        }
    }

    private fun dropUnlessStoring(s: Seen) { if (!config.storeAndForward) unstore(s) }

    private fun sendEnvelope(n: Neighbour, e: Envelope, s: Seen) {
        s.holders += n.link
        stats.envelopesSent++
        sendPacket(n, PACKET_ENVELOPE, e.withTtl(if (s.source == LOCAL) s.ttl else s.ttl - 1).encode())
    }

    private fun sendPacket(n: Neighbour, type: Byte, body: ByteArray) {
        for (frame in Fragments.split(byteArrayOf(type) + body, n.packetNo++, n.mtu)) {
            stats.bytesSent += frame.size
            send(n.link, frame)
        }
    }

    private fun sync(link: Int, now: Long) {
        val n = neighbours[link] ?: return
        val ids = seen.keys.drop(maxOf(0, seen.size - MAX_HAVE))
        // Sent even when empty: "I have nothing" is what makes the neighbour push its store.
        sendPacket(n, PACKET_HAVE, ByteBuffer.allocate(ids.size * 8).apply { ids.forEach { putLong(it.hi) } }.array())
        at(now + config.syncIntervalMs + random.nextLong(config.syncIntervalMs / 4 + 1)) { t ->
            if (neighbours[link] === n) sync(link, t)
        }
    }

    private fun onHave(n: Neighbour, body: ByteArray, now: Long) {
        if (body.size % 8 != 0) { stats.malformed++; return }
        // A list of five bytes can make us send 64 KB, so answer no more often than an honest neighbour would ask.
        if (n.answeredHaveAt?.let { now - it in 0 until config.syncIntervalMs / 2 } == true) { stats.rateLimited++; return }
        n.answeredHaveAt = now
        val b = ByteBuffer.wrap(body)
        val theirs = HashSet<Long>()
        while (b.hasRemaining()) theirs += b.getLong()
        var budget = config.syncBatchBytes
        for ((id, s) in seen) {
            val e = s.stored ?: continue
            if (id.hi in theirs) { s.holders += n.link; continue }
            if (s.forwardPending || (s.source != LOCAL && s.ttl <= 1)) continue
            budget -= e.size
            if (budget < 0) break // the next sync continues from here
            sendEnvelope(n, e, s)
        }
    }

    private fun purge(tag: Id) = seen.values.forEach { s ->
        if (s.stored?.let { it.type == Envelope.DATA && it.tag == tag } == true) { unstore(s); stats.purged++ }
    }

    private fun unstore(s: Seen) {
        storedBytes -= s.stored?.size ?: return
        s.stored = null
        s.holders.clear()
    }

    /** Takes from whichever neighbour filled the most space, so a flooder evicts its own junk first. */
    private fun evict() {
        while (storedBytes > config.storeBytes) {
            val foreign = seen.values.filter { it.stored != null && it.source != LOCAL }
            if (foreign.isEmpty()) return // only our own mail is left, and the messenger bounds that
            val usage = foreign.groupingBy { it.source }.fold(0) { sum, s -> sum + s.stored!!.size }
            val heaviest = usage.maxBy { it.value }.key
            unstore(foreign.first { it.source == heaviest })
            stats.evicted++
        }
    }

    private fun at(time: Long, run: (Long) -> Unit) { timers += Timer(time, timerSeq++, run) }

    companion object {
        const val LOCAL = -1
        const val PACKET_ENVELOPE: Byte = 1
        const val PACKET_HAVE: Byte = 2
        const val MAX_HAVE = 1000
        const val ENVELOPE_COST = 512
        const val CLOCK_SKEW_SEC = 3600L
        private const val SWEEP_MS = 10_000L
    }
}

package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer
import java.util.PriorityQueue
import java.util.TreeMap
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
    /** How much one neighbour can make us push per half [syncIntervalMs]. Must stay well below [burstBytes] or honest peers get rate limited. */
    val syncBatchBytes: Int = 64 shl 10,
    val rateBytesPerSec: Int = 32 shl 10,
    val burstBytes: Int = 256 shl 10,
    val maxLifetimeSec: Long = 24 * 3600,
    val maxSeen: Int = 50_000,
)

/**
 * TTL flooding with deduplication, plus store-and-forward by anti-entropy: on contact, and every
 * [MeshConfig.syncIntervalMs] after that, neighbours swap lists of the envelope IDs they have seen
 * and push whatever the other side lacks (epidemic routing, Vahdat & Becker 2000). A list covers one
 * stated range of the ID space, and only envelopes in that range are pushed in answer:
 *
 * ```
 * from i64 | to i64 (inclusive) | (first 8 bytes of an ID, TTL u8)*
 * ```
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

    /**
     * What one device may use, kept by address so that reconnecting doesn't reset it. An attacker who can change
     * address (easy over BLE) gets a new one each time, so this slows floods down but can't stop them.
     */
    private class Peer(var tokens: Double, var refilledAt: Long) {
        /** What it made us send since [windowStart]: envelopes it lacks, and lists of what we have. */
        var windowStart = 0L
        var pushedBytes = 0
        var lists = 0
        /** IDs first heard from this device or sent in answer to it, oldest first, and the ones among them that are in the store. */
        val ids = LinkedHashSet<Id>()
        val mail = LinkedHashSet<Id>()
        var mailBytes = 0
    }

    private class Neighbour(val link: Int, val mtu: Int, val peer: Peer) {
        val reassembler = Reassembler()
        var packetNo = 0
        /** Where in the ID space our next sync list to them starts. */
        var cursor = Long.MIN_VALUE
    }

    private class Seen(val id: Id, val tag: Id, val expiresAt: Long, val source: Peer, var ttl: Int) {
        /** Null once the envelope has left the store. The ID stays, to recognise replays until expiry. */
        var stored: Envelope? = null
        val holders = HashSet<Int>()
        var copies = 1
        var forwardPending = false
        var reforwarded = false
        /** Made on this device: it starts with its full TTL, at once, to everyone. */
        var ours = false
    }

    private class Timer(val at: Long, val seq: Long, val run: (Long) -> Unit)

    val stats = Stats()
    private val neighbours = LinkedHashMap<Int, Neighbour>()
    private val peers = HashMap<String, Peer>()
    /** Not in [peers], so nothing that a neighbour does can push out our own mail. The messenger bounds that. */
    private val local = Peer(0.0, 0)
    /** Whose envelope the layer above is looking at. A receipt it originates meanwhile counts as theirs, or they could fill [local]. */
    private var hearingFrom: Peer? = null
    private val seen = TreeMap<Id, Seen>()
    private val mailByTag = HashMap<Id, LinkedHashSet<Seen>>() // only what is in the store
    private val delivered = HashMap<Id, Seen>() // tag -> the receipt for it that lasts longest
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

    /** [peer] is the best available name for the device behind the link: its budgets survive a reconnect. */
    fun linkUp(link: Int, mtu: Int, now: Long, peer: String = "link $link") {
        require(mtu >= Fragments.MIN_MTU) { "MTU $mtu is too small" }
        val n = Neighbour(link, mtu, peers.getOrPut(peer) { Peer(config.burstBytes.toDouble(), now) })
        neighbours[link] = n
        if (!config.storeAndForward) return
        val lists = (seen.size + MAX_HAVE - 1) / MAX_HAVE
        // Too many for one meeting: start anywhere, so that short meetings don't always cover the same part.
        if (lists > MAX_LISTS_ON_CONTACT) n.cursor = random.nextLong()
        // Sent even when empty: "I have nothing" is what makes the neighbour push its store.
        repeat(lists.coerceIn(1, MAX_LISTS_ON_CONTACT)) { sendHave(n, now) }
        scheduleSync(n, now)
    }

    fun linkDown(link: Int) { neighbours.remove(link) }

    /** Hands our own envelope to the mesh. Doing it twice (say, after a restart) is harmless. */
    fun originate(e: Envelope, now: Long) {
        if (e.id in seen) return
        accept(e, hearingFrom?.takeIf { e.type == Envelope.RECEIPT } ?: local, null, now)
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
            PACKET_HAVE -> if (config.storeAndForward && charge(n, ENVELOPE_COST, now)) onHave(n, body, now)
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
            seen.values.filter { it.expiresAt <= nowSec }.forEach(::forget)
            val connected = neighbours.values.mapTo(HashSet()) { it.peer }
            peers.values.removeIf { it !in connected && it.ids.isEmpty() && now - it.refilledAt > FORGET_PEER_MS }
        }
    }

    /**
     * Caps the CPU and memory one neighbour can use. It does not stop junk from crowding a slow radio:
     * that needs less than this allows, and nothing tells a relay which envelopes are junk.
     */
    private fun charge(n: Neighbour, cost: Int, now: Long): Boolean {
        val p = n.peer
        p.tokens = minOf(config.burstBytes.toDouble(), p.tokens + maxOf(0, now - p.refilledAt) * config.rateBytesPerSec / 1000.0)
        p.refilledAt = now
        if (p.tokens < cost) { stats.rateLimited++; return false }
        p.tokens -= cost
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
            accept(received.withTtl(ttl), n.peer, n.link, now)
            return
        }
        stats.duplicates++
        s.holders += n.link
        s.copies++
        if (s.forwardPending) {
            s.ttl = maxOf(s.ttl, ttl)
        } else if (ttl > s.ttl && !s.reforwarded) {
            // The first copy took a detour, or a hostile relay cut its TTL to kill the message here.
            // Once per envelope, or feeding us rising TTLs would buy an attacker extra floods. After that a
            // better TTL still reaches neighbours that need it, but through syncs, which have a budget.
            s.reforwarded = true
            s.ttl = ttl
            s.copies = 1
            s.stored?.let { scheduleForward(it, s, now) }
        } else {
            s.ttl = maxOf(s.ttl, ttl)
        }
    }

    private fun accept(e: Envelope, source: Peer, link: Int?, now: Long) {
        val s = Seen(e.id, e.tag, e.expiresAt, source, e.ttl)
        if (link == null) s.ours = true else s.holders += link
        seen[e.id] = s
        source.ids += e.id

        if (e.type == Envelope.RECEIPT) {
            val before = delivered[e.tag]
            if (before == null) purge(e.tag)
            if (before == null || before.expiresAt < e.expiresAt) delivered[e.tag] = s
        }
        // Mail that is already at its destination isn't kept: carrying it further would waste airtime.
        if (e.type == Envelope.RECEIPT || e.tag !in delivered) {
            s.stored = e
            storedBytes += e.size
            source.mail += e.id
            source.mailBytes += e.size
            if (e.type == Envelope.DATA) mailByTag.getOrPut(e.tag) { LinkedHashSet() } += s
            if (link != null) {
                hearingFrom = source
                try { onEnvelope(e) } finally { hearingFrom = null }
            }
            // onEnvelope may have answered with a receipt, which purges this envelope again.
            if (s.stored != null) scheduleForward(e, s, now)
        }
        evict()
    }

    private fun scheduleForward(e: Envelope, s: Seen, now: Long) {
        if (!s.ours && s.ttl <= 1) return dropUnlessStoring(s)
        s.forwardPending = true
        val delay = if (s.ours || config.jitterMs == 0L) 0 else random.nextLong(config.jitterMs)
        at(now + delay) {
            s.forwardPending = false
            when {
                s.stored == null -> Unit // delivered or evicted while we waited
                s.copies >= config.suppressAfter -> stats.suppressed++
                else -> {
                    val lacking = neighbours.values.filter { it.link !in s.holders }
                    val to = if (s.ours || lacking.size <= config.fanout) lacking else lacking.shuffled(random).take(config.fanout)
                    to.forEach { sendEnvelope(it, e, s) }
                }
            }
            dropUnlessStoring(s)
        }
    }

    private fun dropUnlessStoring(s: Seen) { if (!config.storeAndForward) unstore(s) }

    /** What a copy we send carries. Relaying costs one; our own mail starts with all of it. */
    private fun ttlFor(s: Seen) = if (s.ours) s.ttl else s.ttl - 1

    private fun sendEnvelope(n: Neighbour, e: Envelope, s: Seen) {
        s.holders += n.link
        stats.envelopesSent++
        sendPacket(n, PACKET_ENVELOPE, e.withTtl(ttlFor(s)).encode())
    }

    private fun sendPacket(n: Neighbour, type: Byte, body: ByteArray) {
        for (frame in Fragments.split(byteArrayOf(type) + body, n.packetNo++, n.mtu)) {
            stats.bytesSent += frame.size
            send(n.link, frame)
        }
    }

    private fun scheduleSync(n: Neighbour, now: Long) {
        at(now + config.syncIntervalMs + random.nextLong(config.syncIntervalMs / 4 + 1)) { t ->
            if (neighbours[n.link] === n) { sendHave(n, t); scheduleSync(n, t) }
        }
    }

    /** Lists what we have seen from [Neighbour.cursor] on, and says where the list ends, so a gap in it means something. */
    private fun sendHave(n: Neighbour, now: Long) {
        startWindow(n.peer, now)
        if (++n.peer.lists > MAX_LISTS_ON_CONTACT) return // or reconnecting would draw them without end
        val page = seen.tailMap(Id(n.cursor, Long.MIN_VALUE)).values.take(MAX_HAVE + 1)
        val to = if (page.size > MAX_HAVE) page[MAX_HAVE - 1].id.hi else Long.MAX_VALUE
        val listed = page.take(MAX_HAVE)
        val b = ByteBuffer.allocate(16 + listed.size * 9).putLong(n.cursor).putLong(to)
        // The TTL lets a neighbour with a better copy replace one that can't travel on. Mail we no longer keep needs none.
        for (s in listed) b.putLong(s.id.hi).put((if (s.stored == null) NO_NEED else s.ttl).toByte())
        n.cursor = if (to == Long.MAX_VALUE) Long.MIN_VALUE else to + 1
        sendPacket(n, PACKET_HAVE, b.array())
    }

    private fun startWindow(p: Peer, now: Long) {
        if (now - p.windowStart in 0 until config.syncIntervalMs / 2) return
        p.windowStart = now
        p.pushedBytes = 0
        p.lists = 0
    }

    private fun onHave(n: Neighbour, body: ByteArray, now: Long) {
        if (body.size < 16 || (body.size - 16) % 9 != 0) { stats.malformed++; return }
        val p = n.peer
        startWindow(p, now)
        // A list of 17 bytes can ask for everything we have, so what one device can make us send is limited.
        if (p.pushedBytes >= config.syncBatchBytes) { stats.rateLimited++; return }
        val b = ByteBuffer.wrap(body)
        val from = b.getLong()
        val to = b.getLong()
        if (from > to) { stats.malformed++; return }
        val theirs = HashMap<Long, Int>()
        while (b.hasRemaining()) theirs[b.getLong()] = b.get().toInt() and 0xff

        // Our own mail first, then one from each source in turn, so that one source's junk can't hold up the rest.
        val turn = HashMap<Peer, Int>()
        val lacking = seen.subMap(Id(from, Long.MIN_VALUE), true, Id(to, Long.MAX_VALUE), true).values
            .filter { it.stored != null && !it.forwardPending && ttlFor(it) > (theirs[it.id.hi] ?: 0) }
            .map { s -> s to if (s.source === local) -1 else turn.merge(s.source, 1, Int::plus)!! }
            .sortedBy { it.second }
        for ((s, _) in lacking) {
            val e = s.stored!!
            p.pushedBytes += e.size
            if (p.pushedBytes > config.syncBatchBytes) break // they will ask for this range again
            sendEnvelope(n, e, s)
        }
    }

    private fun purge(tag: Id) = mailByTag[tag]?.toList()?.forEach { unstore(it); stats.purged++ }

    private fun unstore(s: Seen) {
        val size = s.stored?.size ?: return
        storedBytes -= size
        s.source.mailBytes -= size
        s.source.mail -= s.id
        mailByTag[s.tag]?.let { it -= s; if (it.isEmpty()) mailByTag -= s.tag }
        s.stored = null
        s.holders.clear()
    }

    private fun forget(s: Seen) {
        unstore(s)
        seen -= s.id
        s.source.ids -= s.id
        if (delivered[s.tag] === s) delivered -= s.tag
    }

    /** Takes the oldest from whichever device filled the most, so a flooder evicts its own junk first. */
    private fun evict() {
        while (storedBytes > config.storeBytes) {
            val p = peers.values.maxByOrNull { it.mailBytes }?.takeIf { it.mailBytes > 0 } ?: break
            unstore(seen.getValue(p.mail.first()))
            stats.evicted++
        }
        while (seen.size > config.maxSeen) {
            val p = peers.values.maxByOrNull { it.ids.size }?.takeIf { it.ids.isNotEmpty() } ?: break
            forget(seen.getValue(p.ids.first()))
            stats.evicted++
        }
    }

    private fun at(time: Long, run: (Long) -> Unit) { timers += Timer(time, timerSeq++, run) }

    companion object {
        const val PACKET_ENVELOPE: Byte = 1
        const val PACKET_HAVE: Byte = 2
        /** IDs per sync list. With 9 bytes each, a full list just fits [Fragments.MAX_PACKET]. */
        const val MAX_HAVE = 900
        const val MAX_LISTS_ON_CONTACT = 8
        const val NO_NEED = 255
        const val ENVELOPE_COST = 512
        const val CLOCK_SKEW_SEC = 3600L
        private const val SWEEP_MS = 10_000L
        private const val FORGET_PEER_MS = 60_000L
    }
}

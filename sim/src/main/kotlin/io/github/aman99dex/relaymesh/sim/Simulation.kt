package io.github.aman99dex.relaymesh.sim

import io.github.aman99dex.relaymesh.core.Envelope
import io.github.aman99dex.relaymesh.core.Fragments
import io.github.aman99dex.relaymesh.core.MeshConfig
import io.github.aman99dex.relaymesh.core.Router
import java.nio.ByteBuffer
import java.util.PriorityQueue
import kotlin.random.Random

/**
 * The radio model. One radio per node sends one frame at a time over point-to-point links (GATT has
 * no broadcast), so a node's own traffic queues behind itself. There is no interference between nodes.
 */
class Radio(
    val rangeM: Double = 30.0,
    val mtu: Int = 185,
    val bitsPerSec: Int = 100_000,
    val overheadBytes: Int = 14,
    val latencyMs: Double = 15.0,
    val loss: Double = 0.0,
)

enum class Role {
    HONEST,
    /** Accepts everything and passes nothing on. */
    BLACKHOLE,
    /** Relays instantly with the TTL cut to 1, hoping honest nodes will drop the good copy as a duplicate. */
    TTL_CUTTER,
    /** Sends junk envelopes as fast as its radio allows. */
    FLOODER,
}

class Result(val sent: Int, val latenciesMs: List<Double>, val acked: Int, val envelopes: Long, val bytes: Long) {
    val delivery get() = latenciesMs.size.toDouble() / sent
    fun latency(p: Double) = latenciesMs.sorted().let { if (it.isEmpty()) Double.NaN else it[((it.size - 1) * p).toInt()] }
}

/** Virtual time in milliseconds. Everything random comes from [seed], so a run can be repeated exactly. */
class Simulation(
    seed: Int,
    private val radio: Radio,
    private val config: MeshConfig,
    /** Node positions at a time in seconds. Neighbours are recomputed once per virtual second. */
    private val positions: (Double) -> Array<DoubleArray>,
    private val roles: List<Role>,
    private val moving: Boolean = false,
) {
    private class Event(val at: Double, val seq: Long, val run: () -> Unit)
    private class Tracked(val to: Int, val sentAt: Double) { var deliveredAt = Double.NaN; var acked = false }

    private val rnd = Random(seed)
    private val n = roles.size
    private val events = PriorityQueue<Event>(compareBy<Event>({ it.at }, { it.seq }))
    private var seq = 0L
    private var now = 0.0
    private val clock get() = EPOCH_MS + now.toLong()
    private val busyUntil = DoubleArray(n)
    private val armedFor = DoubleArray(n) { Double.MAX_VALUE }
    private val linkIds = HashMap<Pair<Int, Int>, Int>() // (from, to) -> link id at `from`
    private val linkEnds = ArrayList<IntArray>() // link id -> (from, to)
    private val tracked = HashMap<io.github.aman99dex.relaymesh.core.Id, Tracked>() // by receipt tag
    private val routers = List(n) { i -> Router(config, Random(rnd.nextInt()), { l, f -> transmit(i, linkEnds[l][1], f) }, { receive(i, it) }) }

    private fun at(time: Double, run: () -> Unit) { events += Event(time, seq++, run) }

    private fun transmit(from: Int, to: Int, frame: ByteArray) {
        if (roles[from] == Role.BLACKHOLE) return
        val done = maxOf(now, busyUntil[from]) + (frame.size + radio.overheadBytes) * 8_000.0 / radio.bitsPerSec
        busyUntil[from] = done
        if (rnd.nextDouble() < radio.loss) return
        at(done + radio.latencyMs) {
            // The link may have gone while the frame was queued.
            linkIds[to to from]?.let { routers[to].onFrame(it, frame, clock); arm(to) }
        }
    }

    private fun receive(node: Int, e: Envelope) {
        if (roles[node] == Role.TTL_CUTTER) {
            val packet = byteArrayOf(Router.PACKET_ENVELOPE) + e.withTtl(1).encode()
            linkIds.keys.filter { it.first == node }.map { it.second }.sorted()
                .forEach { to -> Fragments.split(packet, rnd.nextInt(), radio.mtu).forEach { transmit(node, to, it) } }
        }
        val t = tracked[e.tag] ?: return
        if (e.type == Envelope.DATA && t.to == node && t.deliveredAt.isNaN()) {
            t.deliveredAt = now
            routers[node].originate(Envelope.receipt(config.maxTtl, e.expiresAt, secrets.getValue(e.tag)), clock)
        }
        if (e.type == Envelope.RECEIPT && origin[e.tag] == node) t.acked = true
    }

    private val secrets = HashMap<io.github.aman99dex.relaymesh.core.Id, ByteArray>()
    private val origin = HashMap<io.github.aman99dex.relaymesh.core.Id, Int>()

    fun send(atMs: Double, from: Int, to: Int, payload: Int = 512) = at(atMs) {
        val secret = rnd.nextBytes(Envelope.SECRET_SIZE)
        val tag = Envelope.tagFor(secret)
        secrets[tag] = secret
        origin[tag] = from
        tracked[tag] = Tracked(to, now)
        routers[from].originate(Envelope.data(config.maxTtl, clock / 1000 + 3600, tag, rnd.nextBytes(payload)), clock)
        arm(from)
    }

    private fun arm(i: Int) {
        val d = (routers[i].nextDeadline ?: return) - EPOCH_MS.toDouble()
        if (d >= armedFor[i]) return
        armedFor[i] = d
        at(maxOf(d, now)) { armedFor[i] = Double.MAX_VALUE; routers[i].tick(clock); arm(i) }
    }

    private fun updateLinks() {
        val p = positions(now / 1000)
        for (a in 0 until n) for (b in a + 1 until n) {
            val dx = p[a][0] - p[b][0]; val dy = p[a][1] - p[b][1]
            val near = dx * dx + dy * dy <= radio.rangeM * radio.rangeM
            val up = (a to b) in linkIds
            if (near && !up) {
                val ids = listOf(a to b, b to a).map { (x, y) -> linkEnds.size.also { linkEnds += intArrayOf(x, y); linkIds[x to y] = it } }
                routers[a].linkUp(ids[0], radio.mtu, clock, "node $b"); arm(a)
                routers[b].linkUp(ids[1], radio.mtu, clock, "node $a"); arm(b)
            } else if (!near && up) {
                routers[a].linkDown(linkIds.remove(a to b)!!)
                routers[b].linkDown(linkIds.remove(b to a)!!)
            }
        }
    }

    /** A different junk envelope to every neighbour: the most new messages this radio can inject. */
    private fun flood(i: Int) {
        for (to in 0 until n) if ((i to to) in linkIds) {
            val e = Envelope.data(config.maxTtl, clock / 1000 + 3600, Envelope.tagFor(rnd.nextBytes(16)), rnd.nextBytes(512))
            Fragments.split(byteArrayOf(Router.PACKET_ENVELOPE) + e.encode(), rnd.nextInt(), radio.mtu).forEach { transmit(i, to, it) }
        }
        at(maxOf(busyUntil[i], now + 50)) { flood(i) }
    }

    fun run(durationMs: Double): Result {
        updateLinks()
        if (moving) { var t = 1000.0; while (t < durationMs) { at(t) { updateLinks() }; t += 1000 } }
        roles.forEachIndexed { i, r -> if (r == Role.FLOODER) at(0.0) { flood(i) } }
        while (true) {
            val e = events.poll() ?: break
            if (e.at > durationMs) break
            now = e.at
            e.run()
        }
        val honest = routers.filterIndexed { i, _ -> roles[i] == Role.HONEST }
        return Result(
            tracked.size, tracked.values.filter { !it.deliveredAt.isNaN() }.map { it.deliveredAt - it.sentAt },
            tracked.values.count { it.acked }, honest.sumOf { it.stats.envelopesSent }, honest.sumOf { it.stats.bytesSent },
        )
    }

    private companion object { const val EPOCH_MS = 1_800_000_000_000L }
}

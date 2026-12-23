package io.github.aman99dex.relaymesh.sim

import io.github.aman99dex.relaymesh.core.MeshConfig
import java.io.File
import java.util.Locale
import kotlin.random.Random

val NAIVE = MeshConfig(jitterMs = 0, suppressAfter = Int.MAX_VALUE, fanout = Int.MAX_VALUE, storeAndForward = false)
val SUPPRESSED = MeshConfig(fanout = Int.MAX_VALUE, storeAndForward = false)
val LIMITED = MeshConfig(storeAndForward = false)
val FULL = MeshConfig()

const val SEEDS = 5
const val MESSAGES = 40

class Field(val width: Double, val height: Double) {
    /** Average neighbours = density × π × range². */
    companion object {
        fun square(n: Int, neighbours: Double, rangeM: Double) =
            StrictMath.sqrt((n - 1) * Math.PI * rangeM * rangeM / neighbours).let { Field(it, it) }
    }
}

fun scattered(rnd: Random, n: Int, f: Field) = Array(n) { doubleArrayOf(rnd.nextDouble() * f.width, rnd.nextDouble() * f.height) }

/** Random waypoint: walk to a random point at 1.4 m/s, pick another, repeat. */
fun walkers(rnd: Random, n: Int, f: Field, seconds: Int): (Double) -> Array<DoubleArray> {
    val pos = scattered(rnd, n, f)
    val goal = scattered(rnd, n, f)
    val track = Array(seconds + 1) {
        Array(n) { i ->
            val dx = goal[i][0] - pos[i][0]; val dy = goal[i][1] - pos[i][1]
            val d = StrictMath.sqrt(dx * dx + dy * dy)
            if (d < 1.4) goal[i] = doubleArrayOf(rnd.nextDouble() * f.width, rnd.nextDouble() * f.height)
            else { pos[i][0] += dx / d * 1.4; pos[i][1] += dy / d * 1.4 }
            pos[i].copyOf()
        }
    }
    return { t -> track[t.toInt().coerceAtMost(seconds)] }
}

fun line(n: Int): Array<DoubleArray> = Array(n) { doubleArrayOf(it * 25.0, 0.0) }

/** Share of the pairs that any flood with this TTL could connect. The ceiling for a network that isn't moving. */
fun reachable(p: Array<DoubleArray>, pairs: List<Pair<Int, Int>>, rangeM: Double, ttl: Int): Double = pairs.count { (a, b) ->
    var frontier = setOf(a)
    val seen = HashSet(frontier)
    repeat(ttl) {
        frontier = p.indices.filter { j -> j !in seen && frontier.any { i -> (p[i][0] - p[j][0]).let { it * it } + (p[i][1] - p[j][1]).let { it * it } <= rangeM * rangeM } }.toSet()
        seen += frontier
    }
    b in seen
}.toDouble() / pairs.size

fun pairs(rnd: Random, candidates: List<Int>, count: Int = MESSAGES) = List(count) { candidates.shuffled(rnd).let { it[0] to it[1] } }

fun merge(rs: List<Result>) = Result(rs.sumOf { it.sent }, rs.flatMap { it.latenciesMs }, rs.sumOf { it.acked }, rs.sumOf { it.envelopes }, rs.sumOf { it.bytes })

/** Seeds are independent, so they can run at the same time without changing the results. */
fun <T> perSeed(seeds: Int = SEEDS, run: (Int) -> T): List<T> = (1..seeds).toList().parallelStream().map(run).toList()

/** [n] nodes standing still. The first [badCount] are hostile and never chosen as sender or recipient. */
fun static(config: MeshConfig, n: Int, neighbours: Double, loss: Double = 0.0, bad: Role = Role.HONEST, badCount: Int = 0, seeds: Int = SEEDS): Pair<Result, Double> {
    val radio = Radio(loss = loss)
    val runs = perSeed(seeds) { seed ->
        val rnd = Random(seed)
        val p = scattered(rnd, n, Field.square(n, neighbours, radio.rangeM))
        val traffic = pairs(rnd, (badCount until n).toList())
        val s = Simulation(seed, radio, config, { p }, List(n) { if (it < badCount) bad else Role.HONEST })
        traffic.forEachIndexed { i, (a, b) -> s.send(1_000.0 + i * 3_000, a, b) }
        s.run(1_000.0 + MESSAGES * 3_000 + 180_000) to reachable(p, traffic, radio.rangeM, config.maxTtl)
    }
    return merge(runs.map { it.first }) to runs.map { it.second }.average()
}

const val BUSY_MESSAGES = 3_000

fun busy(config: MeshConfig, messages: Int = BUSY_MESSAGES, seeds: Int = 2) = merge(perSeed(seeds) { seed ->
    val rnd = Random(seed)
    val radio = Radio()
    val s = Simulation(seed, radio, config, walkers(rnd, 40, Field.square(40, 1.5, radio.rangeM), 1800), List(40) { Role.HONEST }, moving = true)
    pairs(rnd, (0 until 40).toList(), messages).forEachIndexed { i, (a, b) -> s.send(1_000.0 + i * 600_000.0 / messages, a, b) }
    s.run(1_800_000.0)
})

private fun pct(x: Double) = String.format(Locale.ROOT, "%.1f%%", x * 100)
private fun num(x: Double) = String.format(Locale.ROOT, "%.1f", x)
private fun sec(ms: Double) = if (ms.isNaN()) "n/a" else String.format(Locale.ROOT, "%.2f s", ms / 1000)
private fun Result.cells() = listOf(pct(delivery), sec(latency(0.5)), sec(latency(0.95)), num(envelopes.toDouble() / sent), num(bytes / 1024.0 / sent))

private fun table(vararg head: String, rows: List<List<String>>) = buildString {
    appendLine(head.joinToString(" | ", "| ", " |"))
    appendLine(head.joinToString("|", "|", "|") { "---" })
    rows.forEach { appendLine(it.joinToString(" | ", "| ", " |")) }
}

private val METRICS = arrayOf("Delivered", "Median", "p95", "Envelope sends per message", "KB sent per message")
private val STRATEGIES = listOf("naive flood" to NAIVE, "+ jitter and suppression" to SUPPRESSED, "+ fan-out of 5" to LIMITED, "+ store-and-forward (default)" to FULL)

fun report() = buildString {
    appendLine("### Hops in a line\n")
    appendLine("Default configuration, no loss, $MESSAGES messages per seed from one end to the other.\n")
    append(table("Hops", *METRICS, rows = (1..8).map { hops ->
        val r = merge(perSeed { seed ->
            Simulation(seed, Radio(), FULL, { line(hops + 1) }, List(hops + 1) { Role.HONEST }).run {
                repeat(MESSAGES) { send(1_000.0 + it * 3_000, 0, hops) }
                run(1_000.0 + MESSAGES * 3_000 + 180_000)
            }
        })
        listOf("$hops") + r.cells()
    }))

    appendLine("\n### Density\n")
    appendLine("100 nodes standing still at random positions. \"Possible\" is the share of sender/recipient pairs joined by a path of at most 7 hops.\n")
    append(table("Average neighbours", "Strategy", "Possible", *METRICS, rows = listOf(4.0, 6.0, 8.0, 12.0, 20.0).flatMap { d ->
        STRATEGIES.map { (name, c) -> static(c, 100, d).let { (r, possible) -> listOf("${d.toInt()}", name, pct(possible)) + r.cells() } }
    }))

    appendLine("\n### Frame loss\n")
    appendLine("100 nodes, 8 neighbours on average. One 512-byte envelope is 4 frames, and losing any of them loses the envelope on that link.\n")
    append(table("Loss per frame", "Strategy", *METRICS, rows = listOf(0.0, 0.05, 0.1, 0.2).flatMap { l ->
        listOf(STRATEGIES.first(), STRATEGIES.last()).map { (name, c) -> listOf(pct(l), name) + static(c, 100, 8.0, loss = l).first.cells() }
    }))

    appendLine("\n### Sparse crowd on the move\n")
    appendLine("40 people walking at 1.4 m/s in a field where the average person has 1.5 neighbours, so there is rarely a complete path. 15 minutes; all messages are sent in the first two.\n")
    append(table("Strategy", *METRICS, "Receipt came back", rows = STRATEGIES.map { (name, c) ->
        val r = merge(perSeed { seed ->
            val rnd = Random(seed)
            val radio = Radio()
            val s = Simulation(seed, radio, c, walkers(rnd, 40, Field.square(40, 1.5, radio.rangeM), 900), List(40) { Role.HONEST }, moving = true)
            pairs(rnd, (0 until 40).toList()).forEachIndexed { i, (a, b) -> s.send(1_000.0 + i * 3_000, a, b) }
            s.run(900_000.0)
        })
        listOf(name) + r.cells() + pct(r.acked.toDouble() / r.sent)
    }))

    appendLine("\n### Many messages at once\n")
    appendLine("The same walking crowd, but $BUSY_MESSAGES messages in the first 10 minutes of 30. Each phone ends up knowing several thousand IDs, far more than one sync list holds.\n")
    append(table("Strategy", *METRICS, "Receipt came back", rows = listOf(STRATEGIES.first(), STRATEGIES.last()).map { (name, c) ->
        val r = busy(c)
        listOf(name) + r.cells() + pct(r.acked.toDouble() / r.sent)
    }))

    appendLine("\n### Hostile relays\n")
    appendLine("100 nodes, 8 neighbours on average. Hostile nodes are never the sender or recipient, and their own traffic is not counted.\n")
    append(table("Attack", "Hostile nodes", *METRICS, rows =
        listOf(0, 10, 30, 50).map { listOf("black hole", "$it") + static(FULL, 100, 8.0, bad = Role.BLACKHOLE, badCount = it).first.cells() } +
        listOf(10, 30).map { listOf("cuts TTL to 1", "$it") + static(FULL, 100, 8.0, bad = Role.TTL_CUTTER, badCount = it).first.cells() } +
        listOf(1, 3).map { listOf("floods junk", "$it") + static(FULL, 100, 8.0, bad = Role.FLOODER, badCount = it, seeds = 3).first.cells() }
    ))
}

fun main(args: Array<String>) {
    val started = System.nanoTime()
    val tables = report()
    print(tables)
    System.err.println("took ${(System.nanoTime() - started) / 1_000_000_000} s")
    val file = File(args.firstOrNull() ?: return)
    val begin = "<!-- results: written by ./gradlew :sim:run, do not edit -->\n"
    val end = "<!-- end of results -->"
    val doc = file.readText().replace("\r\n", "\n")
    file.writeText(doc.substringBefore(begin) + begin + "\n" + tables + "\n" + end + doc.substringAfter(end))
}

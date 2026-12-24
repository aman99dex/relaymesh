package io.github.aman99dex.relaymesh.node

import java.io.File
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Three separate processes. Alice and Carol each connect to Bob and never to each other. Every claim
 * is checked against the processes' own output, and any failure exits with status 1.
 */
fun main() {
    val dir = File.createTempFile("relaymesh-demo", "").also { it.delete(); it.mkdirs() }
    val port = ServerSocket(0).use { it.localPort }
    val tap = File(dir, "bob-saw.bin")
    val nodes = ArrayList<Node>()
    fun start(name: String, vararg args: String) = Node(name, File(dir, name), args.toList()).also { nodes += it }
    fun startEdge(name: String) = start(name, "--peer", "127.0.0.1:$port", "--mtu", "185")

    try {
        step("Starting Alice, Bob and Carol. Alice and Carol can each reach only Bob. Frames are cut to 185 bytes, as on BLE.")
        val bob = start("bob", "--listen", "$port", "--mtu", "185", "--tap", tap.path)
        var alice = startEdge("alice")
        var carol = startEdge("carol")
        bob.expect("LINKS 2")

        step("Alice and Carol swap contact cards (on phones: by scanning each other's QR code). Bob gets no card.")
        val aliceCard = alice.card()
        val carolCard = carol.card()
        alice.send("add $carolCard"); carol.send("add $aliceCard")
        alice.expect("ADDED carol"); carol.expect("ADDED alice")

        step("Alice writes to Carol. The only way there is through Bob.")
        val first = "meet at the north gate"
        alice.send("msg carol $first")
        carol.expect("RECV alice: $first")
        alice.expect("DELIVERED")

        step("Carol's process is killed. Alice writes anyway, then Alice's process is killed as well.")
        carol.kill()
        bob.expect("LINKS 1")
        val second = "gate closed, use the south one"
        alice.send("msg carol $second")
        alice.expect("SENT")
        Thread.sleep(1_000)
        alice.kill()
        bob.expect("LINKS 0")

        step("Only Bob is left, carrying a message he can't read. Carol comes back; Alice stays off.")
        carol = startEdge("carol")
        carol.expect("RECV alice: $second")

        step("Alice comes back and learns from Bob that it arrived.")
        alice = startEdge("alice")
        alice.expect("DELIVERED")

        step("Looking for anything readable in the raw bytes Bob received.")
        bob.send("stats"); bob.expect("STATS")
        bob.kill()
        val seen = String(tap.readBytes(), Charsets.ISO_8859_1)
        check(seen.length > 5_000) { "tap is suspiciously small: ${seen.length} bytes" }
        fun key(card: String, field: Int) = String(java.util.Base64.getUrlDecoder().decode(card.split(":")[field]), Charsets.ISO_8859_1)
        val needles = mapOf(
            "message 1" to first.take(12), "message 2" to second.take(12), "\"alice\"" to "alice", "\"carol\"" to "carol",
            "Alice's root key" to key(aliceCard, 2).take(12), "Carol's root key" to key(carolCard, 2).take(12),
            "Carol's Signal key" to key(carolCard, 3).drop(1).take(12),
        )
        for ((what, bytes) in needles) check(bytes !in seen) { "Bob could see $what" }
        println("     ${seen.length} bytes captured; none of these appear: ${needles.keys.joinToString()}")
        println("\nPASS")
    } catch (e: IllegalStateException) {
        println("\nFAIL: ${e.message}")
        nodes.forEach { it.kill() }
        exitProcess(1)
    } finally {
        nodes.forEach { it.kill() }
        dir.deleteRecursively()
    }
}

private var steps = 0
private fun step(text: String) = println("\n[${++steps}] $text")

private class Node(private val name: String, data: File, args: List<String>) {
    private val process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").path, "-Xmx128m", "-cp", System.getProperty("java.class.path"),
        "io.github.aman99dex.relaymesh.node.MainKt", "--name", name, "--data", data.path, *args.toTypedArray(),
    ).redirectErrorStream(true).start()
    private val lines = LinkedBlockingQueue<String>()

    init {
        thread(isDaemon = true) {
            process.inputStream.bufferedReader().forEachLine {
                if (!it.startsWith("CARD")) println("     $name> $it")
                lines += it
            }
        }
        expect("READY")
    }

    fun send(command: String) = process.outputStream.run { write("$command\n".toByteArray()); flush() }

    fun expect(text: String): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (true) {
            val line = lines.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: error("$name never printed \"$text\"")
            if (text in line) return line
        }
    }

    fun card(): String { send("card"); return expect("CARD").removePrefix("CARD ") }
    fun kill() { process.destroyForcibly().waitFor() }
}

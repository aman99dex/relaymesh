package io.github.aman99dex.relaymesh.node

import io.github.aman99dex.relaymesh.core.Contact
import io.github.aman99dex.relaymesh.core.ContactCard
import io.github.aman99dex.relaymesh.core.FileStore
import io.github.aman99dex.relaymesh.core.Identity
import io.github.aman99dex.relaymesh.core.LanTransport
import io.github.aman99dex.relaymesh.core.MeshConfig
import io.github.aman99dex.relaymesh.core.MeshNode
import io.github.aman99dex.relaymesh.core.Messenger
import io.github.aman99dex.relaymesh.core.Status
import io.github.aman99dex.relaymesh.core.fingerprint
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.ExecutionException
import kotlin.system.exitProcess

private const val USAGE = """relaymesh --name NAME [options]
  --data DIR         where keys and sessions live, UNENCRYPTED (default ./relaymesh-NAME)
  --listen PORT      accept neighbours on this TCP port
  --peer HOST:PORT   dial this neighbour, and keep redialling (repeatable)
  --discover [PORT]  find neighbours by UDP broadcast (default port 47474; needs --listen)
  --mtu BYTES        fragment frames to this size, e.g. 185 to behave like BLE (default 1400)
  --lifetime SEC     how long our messages may live in the mesh (default 86400)
  --tap FILE         append every raw incoming frame to FILE
  --ctl PIPE         read commands from this named pipe instead of stdin

Commands: card | add CARD | msg NAME TEXT | contacts | stats | quit"""

fun main(args: Array<String>) {
    val opts = HashMap<String, MutableList<String>>()
    var i = 0
    while (i < args.size) {
        val key = args[i++]
        if (!key.startsWith("--")) usage("unexpected argument: $key")
        opts.getOrPut(key.drop(2)) { ArrayList() } += if (i < args.size && !args[i].startsWith("--")) args[i++] else ""
    }
    (opts.keys - setOf("name", "data", "listen", "peer", "discover", "mtu", "lifetime", "tap", "ctl")).firstOrNull()?.let { usage("unknown option --$it") }
    fun opt(key: String) = opts[key]?.last()
    val name = opt("name")?.takeIf { it.isNotBlank() } ?: usage("--name is required")

    val store = FileStore(File(opt("data") ?: "relaymesh-$name", "state"))
    val identity = store.get("self", "root")?.let(Identity::fromPrivateKey)
        ?: Identity.generate().also { store.put("self", "root", it.privateKeyBytes()) }

    val listener = object : Messenger.Listener {
        override fun onMessage(from: Contact, id: String, text: String, sentAt: Long) =
            say("RECV ${from.name}: ${text.replace('\n', ' ')}  (${System.currentTimeMillis() - sentAt} ms after it was written)")
        override fun onStatus(id: String, status: Status) = say("STATUS $id $status")
        override fun onDropped(reason: String) = say("DROPPED $reason")
    }
    val tap = opt("tap")?.let { File(it).outputStream() }
    val node = MeshNode(
        identity, store, listener,
        MeshConfig(maxLifetimeSec = opt("lifetime")?.toLong() ?: MeshConfig().maxLifetimeSec),
        tap = tap?.let { out -> { f -> out.write(f); out.flush() } },
        onLinksChanged = { say("LINKS $it") },
    )
    node.add(LanTransport(
        port = opt("listen")?.toInt(),
        peers = opts["peer"].orEmpty().map { InetSocketAddress.createUnresolved(it.substringBeforeLast(':'), it.substringAfterLast(':').toInt()) },
        discoveryPort = opt("discover")?.let { it.toIntOrNull() ?: 47474 },
        mtu = opt("mtu")?.toInt() ?: 1400,
    ))
    say("READY $name ${fingerprint(identity.publicKey)}")

    fun handle(line: String) {
        val (cmd, rest) = line.trim().let { it.substringBefore(' ') to it.substringAfter(' ', "") }
        try {
            when (cmd) {
                "" -> Unit
                "card" -> say("CARD " + node.call { card(name) }.get())
                "add" -> ContactCard.decode(rest)?.let { c -> node.call { addContact(c) }.get(); say("ADDED ${c.name} ${fingerprint(c.publicKey)}") }
                    ?: say("ERROR not a valid contact card")
                "msg" -> {
                    val to = rest.substringBefore(' ')
                    node.call { send(contacts().firstOrNull { it.name == to }?.key ?: error("no contact named $to"), rest.substringAfter(' ')) }.get()
                }
                "contacts" -> node.call { contacts() }.get().forEach { say("CONTACT ${it.name}") }
                "stats" -> say("STATS " + node.stats().get())
                "quit" -> { node.stop(); exitProcess(0) }
                else -> say("ERROR unknown command: $cmd")
            }
        } catch (e: ExecutionException) {
            say("ERROR ${e.cause?.message}")
        }
    }

    val ctl = opt("ctl")
    if (ctl == null) {
        generateSequence(::readLine).forEach(::handle)
        node.stop()
    } else {
        while (true) File(ctl).forEachLine(action = ::handle) // a named pipe reaches EOF each time a writer closes it
    }
}

@Synchronized private fun say(line: String) { println(line); System.out.flush() }

private fun usage(problem: String): Nothing {
    System.err.println("$problem\n\n$USAGE")
    exitProcess(2)
}

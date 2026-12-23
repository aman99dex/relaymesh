package io.github.aman99dex.relaymesh.core

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.random.asKotlinRandom

/** A connection to one neighbour. [send] must not block; a full queue may drop frames, since syncs repair losses. */
interface Link {
    val mtu: Int
    fun send(frame: ByteArray)
    fun close()
}

/** One per radio (ADR 0002). It finds neighbours and moves opaque frames; events may come from any thread. */
interface Transport {
    interface Events {
        fun onUp(link: Link)
        fun onFrame(link: Link, frame: ByteArray)
        fun onDown(link: Link)
    }

    fun start(events: Events)
    fun stop()
}

/** Runs a [Router] and a [Messenger] on one thread and connects them to real transports. */
class MeshNode(
    identity: Identity,
    kv: KeyValueStore,
    listener: Messenger.Listener,
    config: MeshConfig = MeshConfig(),
    /** Sees every raw incoming frame. The demo uses it to show what a relay can observe. */
    private val tap: ((ByteArray) -> Unit)? = null,
    private val onLinksChanged: (Int) -> Unit = {},
) : Transport.Events {
    private val executor = Executors.newSingleThreadScheduledExecutor { Thread(it, "mesh").apply { isDaemon = true } }
    private val links = LinkedHashMap<Int, Link>()
    private val ids = HashMap<Link, Int>()
    private val transports = ArrayList<Transport>()
    private var nextId = 0
    private var armedFor = Long.MAX_VALUE

    private lateinit var messenger: Messenger
    private val router = Router(
        config, java.security.SecureRandom().asKotlinRandom(),
        send = { link, frame -> links[link]?.send(frame) },
        onEnvelope = { messenger.onEnvelope(it) },
    )

    init {
        messenger = Messenger(identity, kv, ::now, { router.originate(it, now()) }, listener, config.maxTtl, config.maxLifetimeSec)
        post { messenger.start() }
        executor.scheduleWithFixedDelay({ guarded { messenger.tick() } }, RETRY_MS, RETRY_MS, TimeUnit.MILLISECONDS)
    }

    private fun now() = System.currentTimeMillis()

    fun add(transport: Transport) { transports += transport; transport.start(this) }

    /** Runs [block] on the mesh thread, the only thread allowed to touch the messenger. */
    fun <T> call(block: Messenger.() -> T): Future<T> = executor.submit(Callable { messenger.block().also { arm() } })

    fun stats(): Future<String> = executor.submit(Callable { "links=${links.size} stored=${router.storedBytes} ${router.stats}" })

    fun stop() {
        transports.forEach { it.stop() }
        executor.shutdown()
        executor.awaitTermination(2, TimeUnit.SECONDS)
    }

    override fun onUp(link: Link) = post {
        val id = nextId++
        links[id] = link
        ids[link] = id
        router.linkUp(id, link.mtu, now())
        onLinksChanged(links.size)
    }

    override fun onFrame(link: Link, frame: ByteArray) = post {
        val id = ids[link] ?: return@post
        tap?.invoke(frame)
        router.onFrame(id, frame, now())
    }

    override fun onDown(link: Link) = post {
        val id = ids.remove(link) ?: return@post
        links -= id
        router.linkDown(id)
        onLinksChanged(links.size)
    }

    private fun post(block: () -> Unit) { if (!executor.isShutdown) executor.execute { guarded(block) } }

    /** An uncaught exception would silently end the periodic task, so report it and keep running. */
    private fun guarded(block: () -> Unit) {
        try { block(); arm() } catch (e: Exception) { e.printStackTrace() }
    }

    private fun arm() {
        val at = router.nextDeadline ?: return
        if (at >= armedFor) return
        armedFor = at
        executor.schedule({ armedFor = Long.MAX_VALUE; guarded { router.tick(now()) } }, maxOf(0, at - now()), TimeUnit.MILLISECONDS)
    }

    private companion object { const val RETRY_MS = 10_000L }
}

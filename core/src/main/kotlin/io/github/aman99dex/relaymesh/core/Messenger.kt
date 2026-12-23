package io.github.aman99dex.relaymesh.core

import java.nio.ByteBuffer
import java.util.UUID

enum class Status {
    /** Waiting for the contact's prekeys. Nothing has left this device. */
    QUEUED,
    /** Encrypted and handed to the mesh. */
    SENT,
    /** The recipient published this message's receipt secret, which only they could know. */
    DELIVERED,
    /** Gave up after [Messenger.GIVE_UP_MS]. */
    FAILED,
}

/**
 * Contacts, sessions and the outbox. Turns text into envelopes for the [Router] and back.
 *
 * Every step that advances a ratchet happens in one [KeyValueStore.transaction] together with saving
 * its result, and envelopes leave only after the commit. So a crash can cause a resend but never a
 * reused message key, and a receipt never goes out for a message that wasn't stored. Not thread-safe.
 */
class Messenger(
    private val identity: Identity,
    private val kv: KeyValueStore,
    private val now: () -> Long,
    private val originate: (Envelope) -> Unit,
    private val listener: Listener,
    private val ttl: Int = MeshConfig().maxTtl,
    private val lifetimeSec: Long = MeshConfig().maxLifetimeSec,
) {
    /** Called inside the transaction, so writes to the same database commit or roll back with the session. */
    interface Listener {
        fun onMessage(from: Contact, id: String, text: String, sentAt: Long)
        /** A message we wrote has been saved. [onStatus] reports what happens to it next. */
        fun onQueued(to: Contact, id: String, text: String) = onStatus(id, Status.QUEUED)
        fun onStatus(id: String, status: Status)
        fun onDropped(reason: String) = Unit
    }

    /**
     * Something we are waiting to hear a receipt for: a text, or a hello when [text] is null.
     * [envelope] is null until there is a session to encrypt with.
     */
    private class Outgoing(val contact: String, val createdAt: Long, val text: String?, val envelope: Envelope?) {
        fun encode(): ByteArray {
            val c = contact.toByteArray()
            val t = text?.toByteArray()
            val e = envelope?.encode() ?: ByteArray(0)
            return ByteBuffer.allocate(8 + 1 + c.size + 2 + (t?.size ?: 0) + e.size)
                .putLong(createdAt).put(c.size.toByte()).put(c)
                .putShort((t?.size ?: -1).toShort()).put(t ?: ByteArray(0)).put(e).array()
        }

        companion object {
            fun decode(bytes: ByteArray): Outgoing {
                val b = ByteBuffer.wrap(bytes)
                fun take(n: Int) = ByteArray(n).also(b::get)
                val createdAt = b.getLong()
                val contact = String(take(b.get().toInt()))
                val len = b.getShort().toInt()
                val text = if (len < 0) null else String(take(len))
                return Outgoing(contact, createdAt, text, Envelope.decode(take(b.remaining())))
            }
        }
    }

    private val sessions = Sessions(identity, kv)
    private val outbound = ArrayList<Envelope>()

    val address: String = identity.publicKey.toB64()

    fun card(name: String): String =
        ContactCard(name, identity.publicKey, sessions.store.identityKeyPair.publicKey.serialize()).encode(identity)

    fun contacts(): List<Contact> = kv.entries("contact").map { (k, v) -> Contact.decode(k, v) }
    private fun contact(key: String) = kv.get("contact", key)?.let { Contact.decode(key, it) }
    private fun outbox() = kv.entries(OUTBOX).mapValues { Outgoing.decode(it.value) }

    /** Call once after construction: puts whatever was still in flight back into the mesh. */
    fun start() {
        // Past this age a sender has given up and its last envelope has expired, so no copy can still arrive.
        val oldest = now() - GIVE_UP_MS - 2 * lifetimeSec * 1000
        kv.entries("received").forEach { (key, at) -> if (ByteBuffer.wrap(at).getLong() < oldest) kv.delete("received", key) }
        outbox().values.forEach { it.envelope?.takeIf(::alive)?.let(originate) }
    }

    /** Both sides have to do this. Envelopes from someone who isn't a contact are ignored. */
    fun addContact(card: ContactCard): Contact = commit {
        val c = Contact(card.publicKey.toB64(), card.name, card.signalKey)
        require(c.key != address) { "that is your own card" }
        kv.put("contact", c.key, c.encode())
        if (!sessions.has(c.key)) sendHello(c)
        c
    }

    fun send(to: String, text: String): String = commit {
        require(text.toByteArray().size <= MAX_TEXT) { "message too long" }
        val c = requireNotNull(contact(to)) { "unknown contact" }
        val id = UUID.randomUUID().toString()
        val o = Outgoing(c.key, now(), text, null)
        kv.put(OUTBOX, id, o.encode())
        listener.onQueued(c, id, text)
        if (sessions.has(c.key)) encryptAndSend(id, o)
        else if (kv.get(OUTBOX, HELLO_KEY + c.key) == null) sendHello(c)
        id
    }

    fun onEnvelope(e: Envelope) {
        if (e.type == Envelope.RECEIPT) return commit { onReceipt(e) }
        val opened = Seal.open(e, sessions.store) ?: return
        val from = contact(opened.sender) ?: return listener.onDropped("not a contact")
        try {
            commit {
                when (opened.kind) {
                    Seal.HELLO -> if (sessions.onHello(from, opened.body) && mayAnswerHello(from)) sendHello(from)
                    Seal.PREKEY_MESSAGE, Seal.MESSAGE -> sessions.decrypt(from.key, opened.kind, opened.body)?.let { onText(from, it) }
                    else -> return@commit // from a newer version; no receipt, so the sender keeps it
                }
                // Also for a message we already had: seeing it again means the first receipt got lost.
                outbound += Envelope.receipt(ttl, e.expiresAt, opened.secret)
                flush(from.key)
            }
        } catch (x: Exception) {
            // libsignal reports forged and undecryptable input with many exception types. All of them mean
            // "ignore this envelope", and the transaction has already undone any partial change.
            listener.onDropped("${x.javaClass.simpleName}: ${x.message}")
        }
    }

    /** Call about once a second. Sends again whatever expired without a receipt. */
    fun tick() {
        val expired = outbox().filterValues { o ->
            if (o.envelope == null) now() - o.createdAt > GIVE_UP_MS else !alive(o.envelope)
        }
        if (expired.isEmpty()) return
        commit {
            for ((id, o) in expired) when {
                now() - o.createdAt > GIVE_UP_MS -> {
                    kv.delete(OUTBOX, id)
                    if (o.text != null) listener.onStatus(id, Status.FAILED)
                }
                o.text == null -> contact(o.contact)?.let(::sendHello)
                sessions.has(o.contact) -> encryptAndSend(id, o)
            }
        }
    }

    private fun onText(from: Contact, plain: ByteArray) {
        val b = ByteBuffer.wrap(plain)
        val id = UUID(b.getLong(), b.getLong()).toString()
        val sentAt = b.getLong()
        val text = String(ByteArray(b.remaining()).also(b::get))
        // The same message re-encrypted after its first envelope expired is new to the ratchet but not to us.
        val key = "${from.key}/$id"
        if (kv.get("received", key) != null) return
        kv.put("received", key, ByteBuffer.allocate(8).putLong(now()).array())
        listener.onMessage(from, id, text, sentAt)
    }

    private fun onReceipt(e: Envelope) {
        val id = outbox().entries.firstOrNull { it.value.envelope?.tag == e.tag }?.key ?: return
        kv.delete(OUTBOX, id)
        if (!id.startsWith(HELLO_KEY)) listener.onStatus(id, Status.DELIVERED)
    }

    /** Twice in a message lifetime is plenty for a contact whose first try got lost, and stops one from drawing 2 KB with every hello. */
    private fun mayAnswerHello(c: Contact): Boolean {
        val last = kv.get("answered", c.key)?.let { ByteBuffer.wrap(it).getLong() }
        if (last != null && now() - last in 0 until lifetimeSec * 1000 / 2) return false
        kv.put("answered", c.key, ByteBuffer.allocate(8).putLong(now()).array())
        return true
    }

    private fun sendHello(c: Contact) {
        val e = seal(c, Seal.HELLO, sessions.hello(c, wantReply = !sessions.has(c.key)))
        val key = HELLO_KEY + c.key
        val createdAt = kv.get(OUTBOX, key)?.let { Outgoing.decode(it).createdAt } ?: now()
        kv.put(OUTBOX, key, Outgoing(c.key, createdAt, null, e).encode())
        outbound += e
    }

    private fun encryptAndSend(id: String, o: Outgoing) {
        val c = contact(o.contact) ?: return
        val uuid = UUID.fromString(id)
        val text = o.text!!.toByteArray()
        val plain = ByteBuffer.allocate(24 + text.size)
            .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits).putLong(o.createdAt).put(text).array()
        val (kind, body) = sessions.encrypt(o.contact, plain)
        val e = seal(c, kind, body)
        kv.put(OUTBOX, id, Outgoing(o.contact, o.createdAt, o.text, e).encode())
        outbound += e
        listener.onStatus(id, Status.SENT)
    }

    private fun flush(contact: String) {
        val waiting = outbox().filterValues { it.contact == contact && it.text != null && it.envelope == null }
        if (waiting.isNotEmpty() && sessions.has(contact)) waiting.forEach(::encryptAndSend)
    }

    private fun seal(to: Contact, kind: Int, body: ByteArray): Envelope {
        val expiresAt = now() / 1000 + lifetimeSec
        // Rounded down so the expiry doesn't reveal to the second when the message was written.
        val rounded = if (lifetimeSec > 2 * EXPIRY_STEP_SEC) expiresAt / EXPIRY_STEP_SEC * EXPIRY_STEP_SEC else expiresAt
        return Seal.seal(to, identity.publicKey, kind, body, ttl, rounded)
    }

    private fun alive(e: Envelope) = e.expiresAt > now() / 1000

    private fun <T> commit(block: () -> T): T {
        val result = try { kv.transaction(block) } catch (e: Throwable) { outbound.clear(); throw e }
        val out = ArrayList(outbound)
        outbound.clear()
        out.forEach(originate)
        return result
    }

    companion object {
        /** UTF-8 bytes. Leaves room for a first message, which also carries a Kyber ciphertext, in the largest bucket. */
        const val MAX_TEXT = 1800
        const val GIVE_UP_MS = 7L * 24 * 3600 * 1000
        private const val EXPIRY_STEP_SEC = 600L
        private const val OUTBOX = "outbox"
        private const val HELLO_KEY = "hello/"
    }
}

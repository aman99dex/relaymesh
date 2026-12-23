package io.github.aman99dex.relaymesh.core

import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.nio.ByteBuffer
import java.security.SecureRandom

/** [key] is the base64url root key: the contact's address everywhere in this codebase. */
class Contact(val key: String, val name: String, val signalKey: ByteArray) {
    internal fun encode() = signalKey + name.toByteArray()

    companion object {
        internal fun decode(key: String, b: ByteArray): Contact {
            val n = ContactCard.SIGNAL_KEY_SIZE
            return Contact(key, String(b, n, b.size - n), b.copyOf(n))
        }
    }
}

/** What an envelope's payload holds once the recipient has opened it. */
internal class Opened(val secret: ByteArray, val kind: Int, val sender: String, val body: ByteArray)

/**
 * The outer layer: HPKE (RFC 9180, libsignal's implementation) to the recipient's Signal identity
 * key. It hides who sent the message and pads it. It adds no secrecy to the text itself, which is
 * already inside a Double Ratchet message. Payload once opened:
 *
 * ```
 * secret 16 | kind u8 | sender root key 32 | length u16 | body | zero padding
 * ```
 */
internal object Seal {
    const val HELLO = 1
    const val PREKEY_MESSAGE = 2
    const val MESSAGE = 3

    private const val INFO = "relaymesh-seal-v1"
    private const val PREFIX = Envelope.SECRET_SIZE + 1 + Identity.KEY_SIZE + 2

    /** HPKE's cost, measured rather than assumed: if libsignal's framing changes, buckets still come out exact. */
    private val OVERHEAD = ECKeyPair.generate().publicKey.seal(ByteArray(1), INFO, ByteArray(0)).size - 1
    val MAX_BODY = Envelope.BUCKETS.last() - OVERHEAD - PREFIX

    fun seal(to: Contact, sender: ByteArray, kind: Int, body: ByteArray, ttl: Int, expiresAt: Long): Envelope {
        require(body.size <= MAX_BODY) { "message too large" }
        val secret = ByteArray(Envelope.SECRET_SIZE).also(SecureRandom()::nextBytes)
        val tag = Envelope.tagFor(secret)
        val bucket = Envelope.BUCKETS.first { it >= OVERHEAD + PREFIX + body.size }
        val plain = ByteBuffer.allocate(bucket - OVERHEAD)
            .put(secret).put(kind.toByte()).put(sender).putShort(body.size.toShort()).put(body).array()
        val aad = Envelope.header(Envelope.DATA, expiresAt, tag)
        return Envelope.data(ttl, expiresAt, tag, IdentityKey(to.signalKey).publicKey.seal(plain, INFO, aad))
    }

    /** Null means "not for me", which is the normal case for a relay. */
    fun open(e: Envelope, store: SignalStore): Opened? {
        val plain = try {
            store.identityKeyPair.privateKey.open(e.payload, INFO, e.header)
        } catch (_: Exception) {
            return null
        }
        if (plain.size < PREFIX) return null
        val b = ByteBuffer.wrap(plain)
        val secret = ByteArray(Envelope.SECRET_SIZE).also(b::get)
        val kind = b.get().toInt()
        val sender = ByteArray(Identity.KEY_SIZE).also(b::get)
        val len = b.getShort().toInt() and 0xffff
        // The secret must match the tag, or relays would reject the receipt we are about to publish.
        if (len > b.remaining() || Envelope.tagFor(secret) != e.tag) return null
        return Opened(secret, kind, sender.toB64(), ByteArray(len).also(b::get))
    }
}

/**
 * 1:1 sessions. All ratchet and key-agreement work is libsignal's (PQXDH, then its Double Ratchet
 * with the post-quantum extension). What is ours is only how prekeys reach the other side: see [hello].
 */
internal class Sessions(private val identity: Identity, private val kv: KeyValueStore) {
    val store = SignalStore(kv)
    private val self = address(identity.publicKey.toB64())

    private fun address(key: String) = SignalProtocolAddress(key, 1)

    /** 1.0 means "only sessions with the post-quantum ratchet count". There are no older clients to be lenient with. */
    fun has(contact: String) = store.loadSession(address(contact))?.hasSenderChain(1.0) == true

    /**
     * A prekey bundle made for one contact and signed by our root key:
     *
     * ```
     * flags u8 | prekey id u32 | registration id u32 | prekey 33 | signed prekey 33 | its signature 64
     * | Kyber-1024 prekey 1569 | its signature 64 | Ed25519 signature 64
     * ```
     *
     * With no server to hand out one-time prekeys, each contact gets a private bundle. That means the
     * first message always has a one-time prekey, which Signal can't promise when its server runs dry.
     * The signature covers the recipient, so a contact can't pass our bundle on as if it were for others.
     */
    fun hello(to: Contact, wantReply: Boolean): ByteArray {
        val id = kv.get("bundle", to.key)?.let { ByteBuffer.wrap(it).getInt() }?.takeIf(store::containsKyberPreKey)
            ?: newBundle(to.key)
        val signed = store.loadSignedPreKey(id)
        val kyber = store.loadKyberPreKey(id)
        val body = ByteBuffer.allocate(HELLO_SIZE - Identity.SIG_SIZE)
            .put(if (wantReply) 1 else 0).putInt(id).putInt(store.localRegistrationId)
            .put(store.loadPreKey(id).keyPair.publicKey.serialize())
            .put(signed.keyPair.publicKey.serialize()).put(signed.signature)
            .put(kyber.keyPair.publicKey.serialize()).put(kyber.signature)
            .array()
        return body + identity.sign(helloSignedBytes(to.key, store.identityKeyPair.publicKey.serialize(), body))
    }

    private fun newBundle(contact: String): Int {
        var id: Int
        do id = 1 + SecureRandom().nextInt(0xfffffe) while (store.containsSignedPreKey(id))
        val now = System.currentTimeMillis()
        val key = store.identityKeyPair.privateKey
        val signed = ECKeyPair.generate()
        val kyber = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        store.storePreKey(id, PreKeyRecord(id, ECKeyPair.generate()))
        store.storeSignedPreKey(id, SignedPreKeyRecord(id, now, signed, key.calculateSignature(signed.publicKey.serialize())))
        store.storeKyberPreKey(id, KyberPreKeyRecord(id, now, kyber, key.calculateSignature(kyber.publicKey.serialize())))
        kv.put("bundle", contact, ByteBuffer.allocate(4).putInt(id).array())
        return id
    }

    /**
     * Starts a session from a contact's hello, unless there already is one: a replayed or late hello
     * must never reset a working session. Returns whether the contact wants our bundle too.
     */
    fun onHello(from: Contact, hello: ByteArray): Boolean {
        require(hello.size == HELLO_SIZE) { "bad hello size" }
        val body = hello.copyOf(HELLO_SIZE - Identity.SIG_SIZE)
        val sig = hello.copyOfRange(body.size, HELLO_SIZE)
        require(Identity.verify(from.key.fromB64(), helloSignedBytes(self.name, from.signalKey, body), sig)) { "bad hello signature" }
        val b = ByteBuffer.wrap(body)
        fun bytes(n: Int) = ByteArray(n).also(b::get)
        val wantReply = b.get().toInt() == 1
        val id = b.getInt()
        val registrationId = b.getInt()
        if (!has(from.key)) {
            val bundle = PreKeyBundle(
                registrationId, 1, id, ECPublicKey(bytes(33)), id, ECPublicKey(bytes(33)), bytes(64),
                IdentityKey(from.signalKey), id, KEMPublicKey(bytes(KYBER_KEY_SIZE)), bytes(64),
            )
            SessionBuilder(store, address(from.key), self).process(bundle) // verifies both prekey signatures
        }
        return wantReply
    }

    // Careful: SessionCipher takes (local, remote) but SessionBuilder takes (remote, local).
    private fun cipher(contact: String) = SessionCipher(store, self, address(contact))

    fun encrypt(to: String, plain: ByteArray): Pair<Int, ByteArray> {
        val m = cipher(to).encrypt(plain)
        return (if (m.type == CiphertextMessage.PREKEY_TYPE) Seal.PREKEY_MESSAGE else Seal.MESSAGE) to m.serialize()
    }

    /** Null for a message we already decrypted once. Throws if it's forged or for a session we don't have. */
    fun decrypt(from: String, kind: Int, body: ByteArray): ByteArray? = try {
        cipher(from).run {
            if (kind == Seal.PREKEY_MESSAGE) decrypt(PreKeySignalMessage(body)) else decrypt(SignalMessage(body))
        }
    } catch (_: DuplicateMessageException) {
        null
    }

    companion object {
        const val KYBER_KEY_SIZE = 1569
        const val HELLO_SIZE = 1 + 4 + 4 + 33 + 33 + 64 + KYBER_KEY_SIZE + 64 + Identity.SIG_SIZE

        private fun helloSignedBytes(recipient: String, signalKey: ByteArray, body: ByteArray) =
            "relaymesh-hello-v1".toByteArray() + recipient.fromB64() + signalKey + body
    }
}

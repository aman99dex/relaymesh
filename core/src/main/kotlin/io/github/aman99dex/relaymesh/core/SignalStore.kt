package io.github.aman99dex.relaymesh.core

import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID

/**
 * libsignal's storage callbacks on top of [KeyValueStore]. Addresses are the contact's root key.
 *
 * Trust differs from Signal's trust-on-first-use: a contact's Signal key comes from a card signed by
 * their root key, so any other key is refused outright and there is no "safety number changed" path.
 */
internal class SignalStore(private val kv: KeyValueStore) : SignalProtocolStore {
    private val identity = IdentityKeyPair(
        kv.get("self", "signal") ?: IdentityKeyPair.generate().serialize().also { kv.put("self", "signal", it) }
    )
    private val registrationId = ByteBuffer.wrap(
        kv.get("self", "registration")
            ?: ByteBuffer.allocate(4).putInt(1 + SecureRandom().nextInt(0x3ffe)).array().also { kv.put("self", "registration", it) }
    ).getInt()

    override fun getIdentityKeyPair() = identity
    override fun getLocalRegistrationId() = registrationId

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
        kv.get("contact", address.name)?.let { IdentityKey(Contact.decode(address.name, it).signalKey) }

    override fun isTrustedIdentity(address: SignalProtocolAddress, key: IdentityKey, direction: IdentityKeyStore.Direction) =
        getIdentity(address) == key

    // Never replaces anything: identities only ever come from signed cards.
    override fun saveIdentity(address: SignalProtocolAddress, key: IdentityKey) = IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED

    override fun loadSession(address: SignalProtocolAddress): SessionRecord? = kv.get("session", address.name)?.let(::SessionRecord)
    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>) =
        addresses.map { loadSession(it) ?: throw NoSessionException(it, "no session") }
    override fun getSubDeviceSessions(name: String): List<Int> = emptyList()
    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) = kv.put("session", address.name, record.serialize())
    override fun containsSession(address: SignalProtocolAddress) = kv.get("session", address.name) != null
    override fun deleteSession(address: SignalProtocolAddress) = kv.delete("session", address.name)
    override fun deleteAllSessions(name: String) = kv.delete("session", name)

    override fun loadPreKey(id: Int) = PreKeyRecord(load("prekey", id))
    override fun storePreKey(id: Int, record: PreKeyRecord) = kv.put("prekey", "$id", record.serialize())
    override fun containsPreKey(id: Int) = kv.get("prekey", "$id") != null
    override fun removePreKey(id: Int) = kv.delete("prekey", "$id")

    override fun loadSignedPreKey(id: Int) = SignedPreKeyRecord(load("signedprekey", id))
    override fun loadSignedPreKeys() = kv.entries("signedprekey").values.map(::SignedPreKeyRecord)
    override fun storeSignedPreKey(id: Int, record: SignedPreKeyRecord) = kv.put("signedprekey", "$id", record.serialize())
    override fun containsSignedPreKey(id: Int) = kv.get("signedprekey", "$id") != null
    override fun removeSignedPreKey(id: Int) = kv.delete("signedprekey", "$id")

    override fun loadKyberPreKey(id: Int) = KyberPreKeyRecord(load("kyberprekey", id))
    override fun loadKyberPreKeys() = kv.entries("kyberprekey").values.map(::KyberPreKeyRecord)
    override fun storeKyberPreKey(id: Int, record: KyberPreKeyRecord) = kv.put("kyberprekey", "$id", record.serialize())
    override fun containsKyberPreKey(id: Int) = kv.get("kyberprekey", "$id") != null

    /** Every bundle we hand out is for one contact and one use, so both private keys can go now. */
    override fun markKyberPreKeyUsed(kyberId: Int, signedId: Int, baseKey: ECPublicKey) {
        kv.delete("kyberprekey", "$kyberId")
        kv.delete("signedprekey", "$signedId")
    }

    private fun load(table: String, id: Int) = kv.get(table, "$id") ?: throw InvalidKeyIdException("no $table $id")

    override fun storeSenderKey(sender: SignalProtocolAddress, id: UUID, record: SenderKeyRecord) = throw UnsupportedOperationException("no groups")
    override fun loadSenderKey(sender: SignalProtocolAddress, id: UUID) = throw UnsupportedOperationException("no groups")
}

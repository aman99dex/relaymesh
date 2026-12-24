package io.github.aman99dex.relaymesh.core

import org.signal.libsignal.protocol.ecc.ECPublicKey

/**
 * What a contact QR code carries: `relaymesh:2:<rootKey>:<signalKey>:<name>:<signature>` (base64url fields).
 *
 * The root key signs the Signal identity key, so verifying one fingerprint also verifies every
 * session. The signature does NOT prove who is holding the phone: that is what comparing
 * fingerprints in person is for.
 *
 * Prekeys are not in the card. A Kyber-1024 public key alone is 1,569 bytes, which makes a QR code
 * too dense to scan reliably, so they travel in a [Hello] over the mesh instead (ADR 0006).
 */
class ContactCard(val name: String, val publicKey: ByteArray, val signalKey: ByteArray) {

    fun encode(signer: Identity): String {
        require(signer.publicKey.contentEquals(publicKey)) { "Card must be signed by its own key" }
        val sig = signer.sign(signedBytes(name, publicKey, signalKey))
        return listOf(PREFIX, publicKey.toB64(), signalKey.toB64(), name.toByteArray().toB64(), sig.toB64()).joinToString(":")
    }

    companion object {
        private const val PREFIX = "relaymesh:2"
        const val MAX_NAME = 64
        const val SIGNAL_KEY_SIZE = 33

        // Domain separation: a signature made for a card can never be replayed as some other message type.
        // Both keys are fixed-size, so the concatenation has only one possible reading.
        private fun signedBytes(name: String, publicKey: ByteArray, signalKey: ByteArray) =
            "relaymesh-card-v2".toByteArray() + publicKey + signalKey + name.toByteArray()

        /** Returns null for anything that isn't a valid, correctly signed card. Never throws on bad input. */
        fun decode(text: String): ContactCard? {
            if (!text.startsWith("$PREFIX:")) return null
            val parts = text.removePrefix("$PREFIX:").split(":")
            if (parts.size != 4) return null
            return runCatching {
                val pub = parts[0].fromB64()
                val signalKey = parts[1].fromB64()
                val name = String(parts[2].fromB64())
                val sig = parts[3].fromB64()
                if (signalKey.size != SIGNAL_KEY_SIZE) return null
                // Try the key out. Some bad ones (all zeros) only fail when we first encrypt to them, as a libsignal panic.
                ECPublicKey(signalKey).seal(ByteArray(1), PREFIX, ByteArray(0))
                if (name.isBlank() || name.length > MAX_NAME || name.any(Char::isISOControl)) return null
                if (!Identity.verify(pub, signedBytes(name, pub, signalKey), sig)) return null
                ContactCard(name, pub, signalKey)
            }.getOrNull()
        }
    }
}

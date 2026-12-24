package io.github.aman99dex.relaymesh

import android.app.Application
import android.util.Log
import io.github.aman99dex.relaymesh.core.Contact as CoreContact
import io.github.aman99dex.relaymesh.core.ContactCard
import io.github.aman99dex.relaymesh.core.Identity
import io.github.aman99dex.relaymesh.core.MeshNode
import io.github.aman99dex.relaymesh.core.Messenger
import io.github.aman99dex.relaymesh.core.Status
import io.github.aman99dex.relaymesh.core.toB64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/** Manual wiring: no DI framework until the object graph actually needs one. */
class RelayMeshApp : Application(), Messenger.Listener {
    val db by lazy { AppDb.open(this) }

    val identity by lazy {
        Identity.fromPrivateKey(KeyVault.secret(File(filesDir, "identity.key")) { Identity.generate().privateKeyBytes() })
    }

    val neighbours = MutableStateFlow(0)

    /** Lives as long as the process. [MeshService] keeps the process alive and gives the node its transports. */
    val node by lazy { MeshNode(identity, RoomStore(db), this, onLinksChanged = { neighbours.value = it }) }

    private val prefs by lazy { getSharedPreferences("profile", MODE_PRIVATE) }
    var displayName: String
        get() = prefs.getString("name", "").orEmpty()
        set(value) = prefs.edit().putString("name", value).apply()

    /** `host:port` of a neighbour to dial, for networks that block broadcast. Empty when unused. */
    var lanPeer: String
        get() = prefs.getString("lanPeer", "").orEmpty()
        set(value) = prefs.edit().putString("lanPeer", value).apply()

    /** The contact whose conversation is on screen, if any, so we don't notify about it. */
    @Volatile var visibleContact: String? = null

    suspend fun myCard(): String = onMesh { card(displayName) }

    suspend fun addContact(card: ContactCard) = onMesh {
        addContact(card)
        db.contacts().upsert(Contact(card.publicKey.toB64(), card.name, System.currentTimeMillis()))
    }

    suspend fun send(contact: String, text: String) { onMesh { send(contact, text) } }

    private suspend fun <T> onMesh(block: Messenger.() -> T): T = withContext(Dispatchers.IO) { node.call(block).get() }

    // These three run inside the messenger's transaction, so history and session state can't disagree.

    override fun onMessage(from: CoreContact, id: String, text: String, sentAt: Long) {
        db.messages().insert(Message(from.key, id, text, sentAt, null, System.currentTimeMillis()))
        if (visibleContact != from.key) MeshService.notifyMessage(this)
    }

    override fun onQueued(to: CoreContact, id: String, text: String) {
        val now = System.currentTimeMillis()
        db.messages().insert(Message(to.key, id, text, now, Status.QUEUED, now))
    }

    override fun onStatus(id: String, status: Status) = db.messages().setStatus(id, status)

    override fun onDropped(reason: String) { Log.d("RelayMesh", "dropped: $reason") }
}

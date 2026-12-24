package io.github.aman99dex.relaymesh

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.test.platform.app.InstrumentationRegistry
import io.github.aman99dex.relaymesh.core.Contact as CoreContact
import io.github.aman99dex.relaymesh.core.Identity
import io.github.aman99dex.relaymesh.core.MeshNode
import io.github.aman99dex.relaymesh.core.Messenger
import io.github.aman99dex.relaymesh.core.Status
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class DbTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "test.db"

    @After fun clean() { context.deleteDatabase(name) }

    @Test fun contactsFromVersion1Survive() {
        System.loadLibrary("sqlcipher")
        val key = KeyVault.secret(File(context.filesDir, "db.key")) { ByteArray(32) { 1 } }
        val v1 = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) =
                db.execSQL("CREATE TABLE Contact (publicKey TEXT NOT NULL, name TEXT NOT NULL, addedAt INTEGER NOT NULL, PRIMARY KEY(publicKey))")
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        SupportOpenHelperFactory(key).create(SupportSQLiteOpenHelper.Configuration.builder(context).name(name).callback(v1).build()).use {
            it.writableDatabase.execSQL("INSERT INTO Contact VALUES ('key', 'Old friend', 5)")
        }
        val db = AppDb.open(context, name) // Room checks the migrated schema against the entities here
        assertEquals(listOf("Old friend"), runBlocking { db.contacts().all().first() }.map { it.name })
        db.close()
    }

    /** Android may restart our service with nothing else running, and then the main thread is the first to touch the node. */
    @Test fun nodeCanBeCreatedOnTheMainThread() {
        val db = AppDb.open(context, name)
        lateinit var node: MeshNode
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            node = MeshNode(Identity.generate(), RoomStore(db), object : Messenger.Listener {
                override fun onMessage(from: CoreContact, id: String, text: String, sentAt: Long) = Unit
                override fun onStatus(id: String, status: Status) = Unit
            })
        }
        assertEquals(0, node.call { contacts().size }.get())
        node.stop()
        db.close()
    }

    @Test fun transactionsRollBackAndTheFileIsEncrypted() {
        val db = AppDb.open(context, name)
        val store = RoomStore(db)
        store.put("t", "k", "findme-findme".toByteArray())
        assertThrows(IllegalStateException::class.java) { store.transaction { store.put("t", "k2", ByteArray(1)); error("boom") } }
        assertNull(store.get("t", "k2"))
        db.close()
        val raw = String(context.getDatabasePath(name).readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.startsWith("SQLite format 3"))
        assertFalse("findme" in raw)
    }
}

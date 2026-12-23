package io.github.aman99dex.relaymesh

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import io.github.aman99dex.relaymesh.core.KeyValueStore
import io.github.aman99dex.relaymesh.core.Status
import kotlinx.coroutines.flow.Flow
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.Callable

@Entity
data class Contact(
    @PrimaryKey val publicKey: String, // base64url Ed25519 key
    val name: String,
    val addedAt: Long,
)

/** The key includes the contact, so one contact can't overwrite another's message by reusing its ID. */
@Entity(primaryKeys = ["contact", "id"])
data class Message(
    val contact: String,
    val id: String,
    val text: String,
    val sentAt: Long,
    /** Null for a message we received. */
    val status: Status?,
    /** When this phone stored it. Lists sort by this, because the sender's clock can be wrong. */
    val storedAt: Long,
)

/** Everything the protocol needs to remember: keys, sessions, outbox. See [RoomStore]. */
@Entity(primaryKeys = ["tbl", "name"])
class Kv(val tbl: String, val name: String, val value: ByteArray)

@Dao
interface ContactDao {
    @Query("SELECT * FROM Contact ORDER BY name COLLATE NOCASE")
    fun all(): Flow<List<Contact>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun upsert(contact: Contact)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM Message WHERE contact = :contact ORDER BY storedAt DESC, rowid DESC")
    fun with(contact: String): Flow<List<Message>>

    @Query("SELECT * FROM Message m WHERE rowid = (SELECT rowid FROM Message WHERE contact = m.contact ORDER BY storedAt DESC, rowid DESC LIMIT 1)")
    fun latest(): Flow<List<Message>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insert(message: Message)

    @Query("UPDATE Message SET status = :status WHERE id = :id AND status IS NOT NULL")
    fun setStatus(id: String, status: Status)
}

@Dao
interface KvDao {
    @Query("SELECT value FROM Kv WHERE tbl = :table AND name = :name")
    fun get(table: String, name: String): ByteArray?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: Kv)

    @Query("DELETE FROM Kv WHERE tbl = :table AND name = :name")
    fun delete(table: String, name: String)

    @Query("SELECT * FROM Kv WHERE tbl = :table ORDER BY rowid")
    fun all(table: String): List<Kv>
}

/** Sessions and chat history share one database, so one transaction covers both. */
class RoomStore(private val db: AppDb) : KeyValueStore {
    override fun get(table: String, key: String) = db.kv().get(table, key)
    override fun put(table: String, key: String, value: ByteArray) = db.kv().put(Kv(table, key, value))
    override fun delete(table: String, key: String) = db.kv().delete(table, key)
    override fun entries(table: String) = db.kv().all(table).associate { it.name to it.value }
    override fun <T> transaction(block: () -> T): T = db.runInTransaction(Callable { block() })
}

/** The whole database file is AES-256 encrypted by SQLCipher; its random key is sealed by [KeyVault]. */
@Database(entities = [Contact::class, Message::class, Kv::class], version = 2, exportSchema = false)
abstract class AppDb : RoomDatabase() {
    abstract fun contacts(): ContactDao
    abstract fun messages(): MessageDao
    abstract fun kv(): KvDao

    companion object {
        private val FROM_1 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE Message (contact TEXT NOT NULL, id TEXT NOT NULL, text TEXT NOT NULL, sentAt INTEGER NOT NULL, status TEXT, storedAt INTEGER NOT NULL, PRIMARY KEY(contact, id))")
                db.execSQL("CREATE TABLE Kv (tbl TEXT NOT NULL, name TEXT NOT NULL, value BLOB NOT NULL, PRIMARY KEY(tbl, name))")
            }
        }

        fun open(context: Context, name: String = "relaymesh.db"): AppDb {
            System.loadLibrary("sqlcipher")
            val key = KeyVault.secret(File(context.filesDir, "db.key")) { ByteArray(32).also(SecureRandom()::nextBytes) }
            return Room.databaseBuilder(context, AppDb::class.java, name)
                .openHelperFactory(SupportOpenHelperFactory(key))
                .addMigrations(FROM_1)
                .build()
        }
    }
}

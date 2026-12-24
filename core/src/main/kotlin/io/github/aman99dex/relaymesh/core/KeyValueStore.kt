package io.github.aman99dex.relaymesh.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/**
 * All protocol state (keys, sessions, contacts, outbox) goes through this. On Android it is a table
 * in the SQLCipher database; the CLI uses [FileStore].
 */
interface KeyValueStore {
    fun get(table: String, key: String): ByteArray?
    fun put(table: String, key: String, value: ByteArray)
    fun delete(table: String, key: String)
    fun entries(table: String): Map<String, ByteArray>

    /** All or nothing: an exception must undo every write made inside. */
    fun <T> transaction(block: () -> T): T
}

open class MemoryStore : KeyValueStore {
    protected var tables = HashMap<String, LinkedHashMap<String, ByteArray>>()
    private var depth = 0

    override fun get(table: String, key: String) = tables[table]?.get(key)

    override fun put(table: String, key: String, value: ByteArray) {
        tables.getOrPut(table) { LinkedHashMap() }[key] = value
        if (depth == 0) commit()
    }

    override fun delete(table: String, key: String) {
        tables[table]?.remove(key)
        if (depth == 0) commit()
    }

    override fun entries(table: String): Map<String, ByteArray> = tables[table]?.let { LinkedHashMap(it) } ?: emptyMap()

    override fun <T> transaction(block: () -> T): T {
        if (depth > 0) return block()
        val before = tables.mapValuesTo(HashMap()) { LinkedHashMap(it.value) }
        depth++
        try {
            return block().also { commit() }
        } catch (e: Throwable) {
            tables = before
            throw e
        } finally {
            depth--
        }
    }

    protected open fun commit() = Unit
}

/**
 * A [MemoryStore] rewritten to disk on every commit. **Not encrypted**: it is for the demo CLI.
 * ponytail: O(total state) per write. Use SQLite if a headless node ever holds more than a few contacts.
 */
class FileStore(private val file: File) : MemoryStore() {
    init {
        if (file.exists()) DataInputStream(ByteArrayInputStream(file.readBytes())).use { d ->
            repeat(d.readInt()) {
                val table = LinkedHashMap<String, ByteArray>()
                tables[d.readUTF()] = table
                repeat(d.readInt()) { table[d.readUTF()] = ByteArray(d.readInt()).also(d::readFully) }
            }
        }
    }

    override fun commit() {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.writeInt(tables.size)
            for ((name, table) in tables) {
                d.writeUTF(name)
                d.writeInt(table.size)
                for ((k, v) in table) { d.writeUTF(k); d.writeInt(v.size); d.write(v) }
            }
        }
        file.absoluteFile.parentFile.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { it.write(out.toByteArray()); it.fd.sync() }
        Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
}

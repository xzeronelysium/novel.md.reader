// Adapted from Mihon (https://github.com/mihonapp/mihon), Apache-2.0:
// core/common cache/TtlDiskCache.kt — trimmed to get/put/remove/warmUp.
package com.mdreader.data.comics

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * A disk cache whose entries expire [ttlMs] after they're written. One file per entry, named
 * after its key's hash, written to a unique temporary file and atomically moved into place —
 * so concurrent writers and crashes can never leave a half-written or corrupted entry behind
 * (the failure mode where a page loaded as garbage forever). [indexFile] records write times
 * in no-backup storage, so clearing the cache directory still leaves the index; it is saved
 * debounced in [scope], and loading reconciles it with the files actually present.
 */
internal class TtlDiskCache(
    private val directory: File,
    private val indexFile: File,
    private val ttlMs: Long,
    scope: CoroutineScope,
    private val saveDelayMs: Long = 2_000L,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private class Entry(val file: File, val size: Long, val writtenAt: Long)

    private val mutex = Mutex()

    // In the order they were written, so the expired ones come first.
    private val entries = LinkedHashMap<String, Entry>()

    private var loaded = false

    private var size = 0L

    private var latestWrite = 0L

    private val saveRequests = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(dispatcher) {
            for (request in saveRequests) {
                delay(saveDelayMs)
                mutex.withLock { saveIndex() }
            }
        }
    }

    /** Loads the entries now, rather than on first use. */
    suspend fun warmUp() = locked {}

    /** The file holding [key]'s value, or null when there's none, it has expired or it was deleted. */
    suspend fun get(key: String): File? = locked {
        val entry = entries[fileName(key)] ?: return@locked null
        if (entry.isExpired() || !entry.file.exists()) {
            remove(entry)
            return@locked null
        }
        entry.file
    }

    /**
     * Stores what [write] writes as [key]'s value, replacing any there is. Nothing is stored
     * when [write] throws: the temporary file is simply deleted.
     */
    @Throws(IOException::class)
    suspend fun put(key: String, write: (OutputStream) -> Unit): File = withContext(dispatcher) {
        // Before the temporary file exists, as loading deletes those left over.
        mutex.withLock { load() }
        val name = fileName(key)
        val temp = tempFile(directory, name)
        try {
            val out = try {
                directory.mkdirs()
                temp.outputStream()
            } catch (_: IOException) {
                // The system deleted the directory in between.
                directory.mkdirs()
                temp.outputStream()
            }
            out.use(write)
            val file = File(directory, name)
            mutex.withLock {
                move(temp, file)
                entries.remove(name)?.let { size -= it.size }
                val entry = Entry(file, file.length(), now())
                entries[name] = entry
                size += entry.size
                latestWrite = maxOf(latestWrite, entry.writtenAt)
                removeExpired()
                changed()
            }
            file
        } finally {
            temp.delete()
        }
    }

    suspend fun remove(key: String): Boolean = locked {
        val entry = entries[fileName(key)] ?: return@locked false
        remove(entry)
        true
    }

    /** Runs [block] on the [dispatcher] holding the lock, once the entries are loaded. */
    private suspend inline fun <T> locked(crossinline block: () -> T): T = withContext(dispatcher) {
        mutex.withLock {
            load()
            settleClock()
            block()
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true

        // Left by a save that never finished.
        indexFile.parentFile
            ?.listFiles { file -> file.name.startsWith("${indexFile.name}.$TEMP_INFIX") }
            ?.forEach { it.delete() }

        val indexed = readIndex()
        var unindexed = false
        directory.listFiles()
            .orEmpty()
            .mapNotNull { file ->
                when {
                    // Left by a write that never finished.
                    TEMP_INFIX in file.name -> null.also { file.delete() }
                    // Written after the index was last saved.
                    else -> indexed[file.name]
                        ?: Entry(file, file.length(), file.lastModified()).also { unindexed = true }
                }
            }
            .sortedBy { it.writtenAt }
            .forEach {
                entries[it.file.name] = it
                size += it.size
                latestWrite = maxOf(latestWrite, it.writtenAt)
            }

        if (unindexed || entries.size != indexed.size) changed()
        removeExpired()
    }

    /** Treats entries written after the current time (a clock going back) as written now. */
    private fun settleClock() {
        val time = now()
        if (time >= latestWrite) return
        for (item in entries.entries) {
            if (item.value.writtenAt > time) item.setValue(Entry(item.value.file, item.value.size, time))
        }
        latestWrite = time
        changed()
    }

    /** The entries the index holds. Lines it can't read are skipped. */
    private fun readIndex(): Map<String, Entry> {
        val indexed = HashMap<String, Entry>()
        try {
            indexFile.useLines { lines ->
                val iterator = lines.iterator()
                if (!iterator.hasNext() || iterator.next() != HEADER) return indexed
                iterator.forEach { line ->
                    val parts = line.split(' ')
                    if (parts.size != 3) return@forEach
                    val writtenAt = parts[1].toLongOrNull() ?: return@forEach
                    val entrySize = parts[2].toLongOrNull() ?: return@forEach
                    indexed[parts[0]] = Entry(File(directory, parts[0]), entrySize, writtenAt)
                }
            }
        } catch (_: IOException) {
            // No index yet, or one that can't be read; the files' modification times stand in.
        }
        return indexed
    }

    private fun removeExpired() {
        settleClock()
        val iterator = entries.values.iterator()
        var removed = false
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.isExpired()) break
            iterator.remove()
            entry.file.delete()
            size -= entry.size
            removed = true
        }
        if (removed) changed()
    }

    private fun remove(entry: Entry) {
        entries.remove(entry.file.name)
        entry.file.delete()
        size -= entry.size
        changed()
    }

    private fun changed() {
        if (saveDelayMs <= 0) {
            saveIndex()
        } else {
            saveRequests.trySend(Unit)
        }
    }

    /** Writes the index as the entries there are now. */
    private fun saveIndex() {
        val parent = indexFile.parentFile ?: return
        val temp = tempFile(parent, indexFile.name)
        try {
            parent.mkdirs()
            temp.bufferedWriter().use { writer ->
                writer.write(HEADER)
                writer.write("\n")
                entries.values.forEach {
                    writer.write("${it.file.name} ${it.writtenAt} ${it.size}\n")
                }
            }
            move(temp, indexFile)
        } catch (_: IOException) {
            // The old index stays, and the next load reconciles it with the files.
        } finally {
            temp.delete()
        }
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun tempFile(parent: File, name: String) = File(parent, "$name.$TEMP_INFIX${UUID.randomUUID()}")

    private fun Entry.isExpired() = now() - writtenAt >= ttlMs

    private fun fileName(key: String): String = sha1Hex(key)

    private companion object {
        const val HEADER = "mdreader.TtlDiskCache 1"
        const val TEMP_INFIX = "tmp-"
    }
}

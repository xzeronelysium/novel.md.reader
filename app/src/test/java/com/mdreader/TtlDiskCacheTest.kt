package com.mdreader

import com.mdreader.data.comics.TtlDiskCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The TTL disk cache behind the comic image cache (adapted from Mihon's TtlDiskCache):
 * entries expire by write time, writes are atomic, and the index survives the cache
 * directory being cleared.
 */
class TtlDiskCacheTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun cache(dir: File, now: () -> Long): Pair<TtlDiskCache, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return TtlDiskCache(
            directory = File(dir, "entries"),
            indexFile = File(dir, "index.txt"),
            ttlMs = 1_000L,
            scope = scope,
            saveDelayMs = 0L,
            now = now,
        ) to scope
    }

    @Test
    fun `put then get returns the file, expired entries are gone`() = runBlocking {
        var now = 10_000L
        val dir = temp.newFolder()
        val (cache, scope) = cache(dir) { now }

        val file = cache.put("page://a") { it.write(byteArrayOf(1, 2, 3)) }
        assertEquals(byteArrayOf(1, 2, 3).toList(), file.readBytes().toList())
        assertEquals(file, cache.get("page://a"))

        now = 10_999L
        assertNotNull(cache.get("page://a"))
        now = 11_000L
        assertNull("entry at its TTL has expired", cache.get("page://a"))
        assertFalse("expired file was removed", file.exists())
        scope.cancel()
    }

    @Test
    fun `a failed write stores nothing and leaves no temp behind`() = runBlocking {
        val dir = temp.newFolder()
        val (cache, scope) = cache(dir) { 0L }

        runCatching {
            cache.put("page://bad") { out ->
                out.write(byteArrayOf(9))
                throw java.io.IOException("disk died")
            }
        }
        assertNull(cache.get("page://bad"))
        val leftovers = dir.walkTopDown().filter { it.isFile && "tmp-" in it.name }.toList()
        assertTrue("no temp files survive a failed write: $leftovers", leftovers.isEmpty())
        scope.cancel()
    }

    @Test
    fun `reopen reconciles from the index and the files themselves`() = runBlocking {
        val dir = temp.newFolder()
        var now = 5_000L
        val (first, scope1) = cache(dir) { now }
        first.put("page://a") { it.write(byteArrayOf(7)) }
        first.put("page://b") { it.write(byteArrayOf(8)) }
        scope1.cancel()

        // A fresh cache over the same folders (index save was immediate at delay 0).
        val (second, scope2) = cache(dir) { now }
        assertNotNull(second.get("page://a"))
        assertNotNull(second.get("page://b"))

        // Index lost: files are adopted by modification time instead.
        File(dir, "index.txt").delete()
        val (third, scope3) = cache(dir) { now }
        assertNotNull(third.get("page://a"))
        scope2.cancel()
        scope3.cancel()

        // Entries also expire across a reopen once their write time passes the TTL.
        now = 6_500L
        val (fourth, scope4) = cache(dir) { now }
        assertNull(fourth.get("page://a"))
        scope4.cancel()
    }

    @Test
    fun `remove drops the entry and its file`() = runBlocking {
        val dir = temp.newFolder()
        val (cache, scope) = cache(dir) { 0L }
        val file = cache.put("page://a") { it.write(byteArrayOf(1)) }

        assertTrue(cache.remove("page://a"))
        assertFalse(file.exists())
        assertFalse(cache.remove("page://a"))
        delay(50)
        scope.cancel()
    }
}

package io.legado.pack.runtime.js

import io.legado.pack.api.PackInstance
import io.legado.pack.runtime.RuntimeTestContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Locks the JS compile-cache mechanics of [JsPackRuntimeProvider]:
 * access-ordered LRU, the 32-entry cap and the 8,388,608-character budget.
 *
 * The cache is production-private on purpose. This test only ever *reads*
 * `cache`, `sourceSizes` and `cachedChars` through reflection
 * (get/size/keys); it never puts, removes, clears or adds a production test
 * hook. Keys are not rebuilt here: an entry is located through the recorded
 * source length (`sourceSizes[key] == source.length`, with distinct lengths
 * per source) so the test cannot silently agree with a changed key format.
 *
 * "Cache hit" evidence is the exact compiled `Script` object identity plus the
 * LRU tail position after the access-ordered `cache[key]` read — never timing.
 */
class JsCompileCacheContractTest {

    @Test(timeout = 60_000)
    fun compileCacheStatsReportsExactUsageWithoutTouchingLruOrder() {
        val provider = JsPackRuntimeProvider()
        val empty = provider.compileCacheStats()
        assertEquals("host-provider", empty.scope)
        assertEquals(0, empty.entries)
        assertEquals(0L, empty.sourceChars)
        assertEquals(32, empty.maxEntries)
        assertEquals(8_388_608L, empty.maxSourceChars)
        assertNull("a plain provider snapshot is initialized, not a known-empty placeholder", empty.reason)

        val sources = (1..3).map { index -> sourceOfLength(300 + index, index) }
        val contexts = sources.map { RuntimeTestContext(it) }
        val instances = ArrayList<PackInstance>()
        try {
            instances += load(provider, contexts[0])
            instances += load(provider, contexts[1])
            val keysBefore = cacheOf(provider).keys.toList()
            val stats = provider.compileCacheStats()
            assertEquals(2, stats.entries)
            assertEquals(sources[0].length.toLong() + sources[1].length, stats.sourceChars)
            assertEquals(32, stats.maxEntries)
            assertEquals(8_388_608L, stats.maxSourceChars)
            assertEquals(
                "reading the stats must not touch LinkedHashMap access order",
                keysBefore,
                cacheOf(provider).keys.toList(),
            )

            // A cache hit reorders the LRU; a later stats read must preserve it.
            instances += load(provider, contexts[0])
            val afterHit = cacheOf(provider).keys.toList()
            assertEquals(2, provider.compileCacheStats().entries)
            assertEquals(
                "stats must not count as a cache access",
                afterHit,
                cacheOf(provider).keys.toList(),
            )
            assertEquals("a hit must not change the character accounting", sources[0].length.toLong() + sources[1].length, provider.compileCacheStats().sourceChars)
        } finally {
            instances.forEach { it.close() }
        }
    }

    @Test(timeout = 60_000)
    fun sameSourceReloadReusesTheCompiledScriptWithoutSharingScope() {
        val provider = JsPackRuntimeProvider()
        val sourceOne = "var count = 0; globalThis.__packExports = { hello: function() { return ++count; } };"
        val sourceTwo = "globalThis.__packExports = { hello: function() { return 99; } };/* different source, different key */"
        assertNotEquals("the two sources must differ in length so sourceSizes can identify their keys", sourceOne.length, sourceTwo.length)
        val contextOne = RuntimeTestContext(sourceOne)
        val contextTwo = RuntimeTestContext(sourceTwo)
        val instances = ArrayList<PackInstance>()
        try {
            val firstOne = load(provider, contextOne)
            instances += firstOne
            assertEquals("the first load must insert exactly one cache entry", 1, cacheOf(provider).size)
            val oneKey = keyForLength(provider, sourceOne.length)
            val compiledOnce = cacheOf(provider)[oneKey]
            assertNotNull("the first load must have inserted a compiled Script", compiledOnce)

            instances += load(provider, contextTwo)
            assertEquals("a second distinct source must add exactly one entry", 2, cacheOf(provider).size)

            val secondOne = load(provider, contextOne)
            instances += secondOne
            assertEquals("reloading the same source must hit the cache instead of inserting", 2, cacheOf(provider).size)
            assertEquals("a cache hit must move the entry to the most-recently-used end", oneKey, cacheOf(provider).keys.last())
            assertSame(
                "reloading the same source must reuse the exact compiled Script object",
                compiledOnce,
                cacheOf(provider)[oneKey],
            )

            // The compiled script is shared, but every load still gets its own scope.
            assertEquals("1", firstOne.invoke("hello", "null", contextOne.call()))
            assertEquals("2", firstOne.invoke("hello", "null", contextOne.call()))
            assertEquals("1", secondOne.invoke("hello", "null", contextOne.call()))
        } finally {
            instances.forEach { it.close() }
        }
    }

    @Test(timeout = 120_000)
    fun lruEvictionKeepsThirtyTwoEntriesAndDropsTheLeastRecentlyUsedOne() {
        val provider = JsPackRuntimeProvider()
        // One distinct source length per entry so sourceSizes can identify keys.
        val sources = (1..33).map { index -> sourceOfLength(200 + index, index) }
        val contexts = sources.map { RuntimeTestContext(it) }
        val instances = ArrayList<PackInstance>()
        try {
            for (index in 0 until 32) {
                instances += load(provider, contexts[index])
            }
            assertEquals("32 distinct sources must fill the cache", 32, cacheOf(provider).size)
            assertEquals(32, sourceSizesOf(provider).size)
            assertEquals("cachedChars must equal the sum of the recorded source sizes", sourceSizesOf(provider).values.sum(), cachedCharsOf(provider))

            val firstKey = keyForLength(provider, sources[0].length)
            val secondKey = keyForLength(provider, sources[1].length)

            // A cache hit on the oldest entry must touch it (accessOrder).
            instances += load(provider, contexts[0])
            assertEquals("a cache hit must not grow the cache", 32, cacheOf(provider).size)
            assertEquals("a cache hit must move the entry to the most-recently-used end", firstKey, cacheOf(provider).keys.last())

            instances += load(provider, contexts[32])
            assertEquals("the 33rd distinct source must evict exactly one entry", 32, cacheOf(provider).size)
            assertTrue("the touched entry must survive", sourceSizesOf(provider).containsKey(firstKey))
            assertFalse(
                "the least recently used entry (not the oldest inserted) must be evicted",
                sourceSizesOf(provider).containsKey(secondKey),
            )
            assertTrue("the 33rd source must be cached", sourceSizesOf(provider).containsKey(keyForLength(provider, sources[32].length)))
            assertEquals("cachedChars must stay consistent after eviction", sourceSizesOf(provider).values.sum(), cachedCharsOf(provider))
            val stats = provider.compileCacheStats()
            assertEquals("X3 snapshot must report the same entry count as the cache", 32, stats.entries)
            assertEquals(
                "X3 snapshot must report the same character budget usage as the cache",
                cachedCharsOf(provider).toLong(),
                stats.sourceChars,
            )
            assertEquals(32, stats.maxEntries)
            assertEquals(8_388_608L, stats.maxSourceChars)
        } finally {
            instances.forEach { it.close() }
        }
    }

    @Test(timeout = 180_000)
    fun characterBudgetEvictsTheOldestEntryAndKeepsTheAccountingConsistent() {
        val provider = JsPackRuntimeProvider()
        // Four ~1.9M-char sources plus 900k exceed 8,388,608 by 111,398 chars;
        // evicting the oldest 1,900,000-char entry brings the budget back under.
        val lengths = listOf(1_900_000, 1_900_001, 1_900_002, 1_900_003, 900_000)
        val sources = lengths.mapIndexed { index, length -> sourceOfLength(length, index + 1) }
        val contexts = sources.map { RuntimeTestContext(it) }
        val instances = ArrayList<PackInstance>()
        try {
            for (index in 0 until 4) {
                instances += load(provider, contexts[index])
            }
            assertEquals(4, cacheOf(provider).size)
            assertEquals(7_600_006, cachedCharsOf(provider))

            val evictedKey = keyForLength(provider, lengths[0])
            instances += load(provider, contexts[4])
            assertEquals("an over-budget insertion must evict only until the budget fits", 4, cacheOf(provider).size)
            assertEquals(6_600_006, cachedCharsOf(provider))
            assertFalse("the least recently used entry must be evicted first", sourceSizesOf(provider).containsKey(evictedKey))
            assertEquals(
                "cachedChars must equal the sum of the recorded source sizes",
                cachedCharsOf(provider),
                sourceSizesOf(provider).values.sum(),
            )
            assertEquals(
                "only the four surviving sources must remain recorded",
                setOf(1_900_001, 1_900_002, 1_900_003, 900_000),
                sourceSizesOf(provider).values.toSet(),
            )
        } finally {
            instances.forEach { it.close() }
        }
    }

    private fun load(provider: JsPackRuntimeProvider, context: RuntimeTestContext): PackInstance =
        provider.load(context.ref, context.manifest.components.single(), context, context.call())

    /** A compilable pack source of exactly [targetLength] ASCII characters. */
    private fun sourceOfLength(targetLength: Int, id: Int): String {
        val head = "globalThis.__packExports={hello:function(){return $id;}};"
        val padding = targetLength - head.length - 4 // surrounding /* and */
        require(padding >= 0) { "target length $targetLength is too small for '$head'" }
        return head + "/*" + "p".repeat(padding) + "*/"
    }

    private fun keyForLength(provider: JsPackRuntimeProvider, length: Int): String {
        val matches = sourceSizesOf(provider).filterValues { it == length }.keys
        assertEquals("exactly one cache key must record source length $length", 1, matches.size)
        return matches.single()
    }

    @Suppress("UNCHECKED_CAST")
    private fun cacheOf(provider: JsPackRuntimeProvider): LinkedHashMap<String, Any> =
        readField(provider, "cache") as LinkedHashMap<String, Any>

    @Suppress("UNCHECKED_CAST")
    private fun sourceSizesOf(provider: JsPackRuntimeProvider): Map<String, Int> =
        readField(provider, "sourceSizes") as Map<String, Int>

    private fun cachedCharsOf(provider: JsPackRuntimeProvider): Int = readField(provider, "cachedChars") as Int

    /** Read-only reflection: get the field value, never mutate production state. */
    private fun readField(provider: JsPackRuntimeProvider, name: String): Any =
        JsPackRuntimeProvider::class.java.getDeclaredField(name).run {
            isAccessible = true
            get(provider)!!
        }
}
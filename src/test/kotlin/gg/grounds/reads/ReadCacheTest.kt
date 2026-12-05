package gg.grounds.reads

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ReadCacheTest {
    private var now = 0L
    private val pending = LinkedBlockingQueue<Runnable>()
    private val calls = AtomicInteger()

    private fun cache(capacity: Int = 4) =
        ReadCache<String, Int>(
            freshFor = Duration.ofSeconds(15),
            maxAge = Duration.ofSeconds(180),
            capacity = capacity,
            executor = { pending.add(it) },
            clock = { now },
            waitFor = Duration.ofMillis(100),
            retryAfter = Duration.ofSeconds(5),
        )

    private fun load(cache: ReadCache<String, Int>, key: String = "a", value: Int = 1): Int {
        val result =
            CompletableFuture.supplyAsync {
                cache.get(key) {
                    calls.incrementAndGet()
                    value
                }
            }
        pending.poll(2, TimeUnit.SECONDS)?.run()
        return result.get(2, TimeUnit.SECONDS)
    }

    @Test
    fun `source failures retain their cause for one diagnostic per refresh`() {
        val failures = mutableListOf<Exception>()
        val cause = IllegalStateException("database unavailable")
        val cache =
            ReadCache<String, Int>(
                Duration.ofSeconds(15),
                Duration.ofSeconds(180),
                4,
                executor = { it.run() },
                clock = { now },
                onFailure = { failures.add(it) },
            )
        repeat(30) { assertThrows<ReadUnavailableException> { cache.get("a") { throw cause } } }
        assertEquals(1, failures.size)
        assertSame(cause, failures.single())
    }

    @Test
    fun `fresh values avoid the source and expire at the fresh boundary`() {
        val cache = cache()
        assertEquals(1, load(cache))
        now = Duration.ofSeconds(14).toNanos()
        assertEquals(
            1,
            cache.get("a") {
                calls.incrementAndGet()
                2
            },
        )
        assertEquals(1, calls.get())
        now = Duration.ofSeconds(15).toNanos()
        assertEquals(
            1,
            cache.get("a") {
                calls.incrementAndGet()
                2
            },
        )
        assertEquals(1, pending.size)
        pending.remove().run()
        assertEquals(2, cache.get("a") { error("must stay cached") })
    }

    @Test
    fun `concurrent cold requests share one source read`() {
        val cache =
            ReadCache<String, Int>(
                Duration.ofSeconds(15),
                Duration.ofSeconds(180),
                4,
                { pending.add(it) },
                { now },
                Duration.ofSeconds(3),
                Duration.ofSeconds(5),
            )
        val threads = Executors.newFixedThreadPool(32)
        try {
            val ready = CountDownLatch(32)
            val start = CountDownLatch(1)
            val results =
                (1..32).map {
                    threads.submit<Int> {
                        ready.countDown()
                        start.await()
                        cache.get("a") {
                            calls.incrementAndGet()
                            7
                        }
                    }
                }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            pending.poll(2, TimeUnit.SECONDS)!!.run()
            assertEquals(List(32) { 7 }, results.map { it.get(3, TimeUnit.SECONDS) })
            assertEquals(1, calls.get())
            assertTrue(pending.isEmpty())
        } finally {
            threads.shutdownNow()
        }
    }

    @Test
    fun `a cold timeout does not start a second source read`() {
        val cache = cache()
        assertThrows<ReadUnavailableException> { cache.get("a") { 1 } }
        assertThrows<ReadUnavailableException> { cache.get("a") { 2 } }
        assertEquals(1, pending.size)
        pending.remove().run()
        assertEquals(1, cache.get("a") { error("must stay cached") })
    }

    @Test
    fun `failed refresh keeps the previous value without extending its hard age`() {
        val cache = cache()
        load(cache)
        now = Duration.ofSeconds(16).toNanos()
        repeat(30) {
            assertEquals(
                1,
                cache.get("a") {
                    calls.incrementAndGet()
                    error("database offline")
                },
            )
        }
        assertEquals(1, pending.size)
        pending.remove().run()
        repeat(30) { assertEquals(1, cache.get("a") { error("backoff must suppress reads") }) }
        assertTrue(pending.isEmpty())
        assertEquals(2, calls.get())
        now = Duration.ofSeconds(180).toNanos()
        assertThrows<ReadUnavailableException> { cache.get("a") { 9 } }
    }

    @Test
    fun `cold failures also observe retry backoff`() {
        val cache = cache()
        val result =
            CompletableFuture.supplyAsync {
                assertThrows<ReadUnavailableException> {
                    cache.get("a") {
                        calls.incrementAndGet()
                        error("database offline")
                    }
                }
            }
        pending.poll(2, TimeUnit.SECONDS)!!.run()
        result.get(2, TimeUnit.SECONDS)
        assertThrows<ReadUnavailableException> {
            cache.get("a") {
                calls.incrementAndGet()
                2
            }
        }
        assertEquals(1, calls.get())
        assertTrue(pending.isEmpty())
        now = Duration.ofSeconds(5).toNanos()
        assertEquals(2, load(cache, value = 2))
    }

    @Test
    fun `invalidating during a refresh prevents the old result repopulating the cache`() {
        val cache = cache()
        assertThrows<ReadUnavailableException> { cache.get("a") { 1 } }
        val old = pending.remove()
        cache.clear()
        old.run()
        assertEquals(2, load(cache, value = 2))
    }

    @Test
    fun `full cache evicts idle values but never starts duplicate active loads`() {
        val cache = cache(capacity = 1)
        load(cache)
        assertEquals(2, load(cache, "b", 2))
        assertEquals(3, load(cache, "a", 3))
        cache.clear()
        assertThrows<ReadUnavailableException> { cache.get("a") { 1 } }
        assertThrows<ReadUnavailableException> { cache.get("b") { 2 } }
        assertEquals(1, pending.size)
    }

    @Test
    fun `rejected refresh returns stale data and backs off`() {
        var reject = false
        val cache =
            ReadCache<String, Int>(
                Duration.ofSeconds(15),
                Duration.ofSeconds(180),
                4,
                {
                    if (reject) throw java.util.concurrent.RejectedExecutionException()
                    else it.run()
                },
                { now },
                Duration.ofSeconds(1),
                Duration.ofSeconds(5),
            )
        assertEquals(1, cache.get("a") { 1 })
        now = Duration.ofSeconds(16).toNanos()
        reject = true
        assertEquals(1, cache.get("a") { 2 })
        now = Duration.ofSeconds(180).toNanos()
        assertThrows<ReadUnavailableException> { cache.get("a") { 2 } }
    }
}

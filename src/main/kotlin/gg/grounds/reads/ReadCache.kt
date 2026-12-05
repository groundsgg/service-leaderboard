package gg.grounds.reads

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class ReadUnavailableException(cause: Throwable? = null) :
    RuntimeException("Leaderboard data is temporarily unavailable.", cause)

/** Bounded, per-instance snapshots with one refresh per key and a hard age limit. */
internal class ReadCache<K, V>(
    freshFor: Duration,
    maxAge: Duration,
    private val capacity: Int,
    private val executor: Executor,
    private val clock: () -> Long = System::nanoTime,
    private val waitFor: Duration = Duration.ofSeconds(1),
    retryAfter: Duration = Duration.ofSeconds(5),
    private val observe: (String) -> Unit = {},
    private val onFailure: (Exception) -> Unit = {},
) {
    private val freshNanos = freshFor.toNanos()
    private val maxAgeNanos = maxAge.toNanos()
    private val retryNanos = retryAfter.toNanos()

    private data class Snapshot<V>(val value: V, val startedAt: Long)

    private class Entry<V> {
        var snapshot: Snapshot<V>? = null
        var inFlight: CompletableFuture<Snapshot<V>>? = null
        var retryAt: Long? = null
    }

    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)

    init {
        require(capacity > 0 && freshNanos > 0 && maxAgeNanos >= freshNanos)
        require(!waitFor.isNegative && !waitFor.isZero && retryNanos > 0)
    }

    fun get(key: K, load: () -> V): V {
        val pending =
            synchronized(entries) {
                val now = clock()
                val entry = entries[key] ?: newEntry(key)
                entry.snapshot?.let {
                    if (now - it.startedAt < freshNanos) {
                        observe("fresh")
                        return it.value
                    }
                }
                val refresh =
                    entry.inFlight
                        ?: if (entry.retryAt?.let { now - it >= 0 } != false) {
                            refresh(entry, load)
                        } else null
                entry.snapshot?.let {
                    if (clock() - it.startedAt < maxAgeNanos) {
                        observe("stale")
                        return it.value
                    }
                }
                observe("miss")
                refresh ?: throw ReadUnavailableException()
            }
        try {
            val snapshot = pending.get(waitFor.toNanos(), TimeUnit.NANOSECONDS)
            if (clock() - snapshot.startedAt >= maxAgeNanos) throw ReadUnavailableException()
            return snapshot.value
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ReadUnavailableException(error)
        } catch (error: TimeoutException) {
            // Do not cancel the shared refresh: other callers still need its result.
            observe("timeout")
            throw ReadUnavailableException(error)
        } catch (error: ExecutionException) {
            throw ReadUnavailableException(error.cause)
        }
    }

    private fun newEntry(key: K): Entry<V> {
        if (entries.size >= capacity) {
            val victim =
                entries.entries.firstOrNull { it.value.inFlight == null }
                    ?: run {
                        observe("rejected")
                        throw ReadUnavailableException()
                    }
            entries.remove(victim.key)
        }
        return Entry<V>().also { entries[key] = it }
    }

    private fun refresh(entry: Entry<V>, load: () -> V): CompletableFuture<Snapshot<V>> {
        val future = CompletableFuture<Snapshot<V>>()
        entry.inFlight = future
        try {
            executor.execute {
                val started = clock()
                try {
                    val snapshot = Snapshot(load(), started)
                    synchronized(entries) {
                        // The entry is never reinserted after clear() or eviction.
                        entry.snapshot = snapshot
                        entry.retryAt = null
                        entry.inFlight = null
                    }
                    observe("loaded")
                    future.complete(snapshot)
                } catch (error: Exception) {
                    failed(entry, future, error, "failed")
                }
            }
        } catch (error: RejectedExecutionException) {
            failed(entry, future, error, "rejected")
        }
        return future
    }

    private fun failed(
        entry: Entry<V>,
        future: CompletableFuture<Snapshot<V>>,
        error: Exception,
        outcome: String,
    ) {
        synchronized(entries) {
            entry.retryAt = clock() + retryNanos
            entry.inFlight = null
        }
        observe(outcome)
        if (outcome == "failed") onFailure(error)
        future.completeExceptionally(error)
    }

    fun clear() = synchronized(entries) { entries.clear() }
}

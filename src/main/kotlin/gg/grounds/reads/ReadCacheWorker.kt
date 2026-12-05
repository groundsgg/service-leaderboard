package gg.grounds.reads

import jakarta.annotation.PreDestroy
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A small bulkhead shared by all public ranking caches in this instance. */
@ApplicationScoped
class ReadCacheWorker(private val executor: Executor) : Executor {
    @Inject
    constructor() :
        this(
            ThreadPoolExecutor(
                2,
                2,
                0,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(32),
                { task -> Thread(task, "leaderboard-read-refresh").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
        )

    override fun execute(command: Runnable) = executor.execute(command)

    @PreDestroy
    fun close() {
        (executor as? ExecutorService)?.shutdownNow()
    }
}

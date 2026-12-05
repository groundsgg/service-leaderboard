package gg.grounds.support

import gg.grounds.domain.LeaderboardRepository
import gg.grounds.reads.LeaderboardReads
import gg.grounds.reads.ReadCacheWorker
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.concurrent.Executor

/** Direct execution keeps unrelated REST/stream tests independent of refresh threads. */
fun rankingReads(repo: LeaderboardRepository) =
    LeaderboardReads(repo, SimpleMeterRegistry(), ReadCacheWorker(Executor { it.run() }))

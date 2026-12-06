package gg.grounds.persistence

import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Duration
import javax.sql.DataSource
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger

/**
 * Forgets version-fenced idempotency keys once they are older than the window.
 *
 * Every rated result leaves one row per player, so without this the ledger only ever grows. The
 * Unversioned rows are retained permanently because no finite redelivery window can prove that a
 * late duplicate is impossible. Existing rows are retained conservatively after the migration.
 *
 * Several instances may run this at once (the satellite copy and the core consumer share one
 * schema); a DELETE by age is safe to repeat.
 */
@ApplicationScoped
class IdempotencyPruner
@Inject
constructor(
    private val dataSource: DataSource,
    @param:ConfigProperty(name = "grounds.leaderboard.submit.idempotency-window")
    private val window: Duration,
    @param:ConfigProperty(name = "grounds.leaderboard.submit.idempotency-prune.enabled")
    private val enabled: Boolean,
) {

    @Scheduled(
        every = "{grounds.leaderboard.submit.idempotency-prune.every}",
        delayed = "1m",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun scheduledPrune() {
        if (!enabled) return
        try {
            val removed = prune()
            if (removed > 0)
                LOG.infof("Pruned idempotency keys (removed=%d, window=%s)", removed, window)
        } catch (e: Exception) {
            LOG.warnf(e, "Idempotency prune failed, will retry on the next run")
        }
    }

    /** Deletes only version-fenced keys last seen before now minus the window; returns how many. */
    fun prune(): Int =
        dataSource.connection.use { c ->
            c.prepareStatement(
                    "DELETE FROM leaderboard_submit_idempotency " +
                        "WHERE revision_fenced AND seen_at < NOW() - make_interval(secs => ?)"
                )
                .use { ps ->
                    ps.setLong(1, window.seconds)
                    ps.executeUpdate()
                }
        }

    private companion object {
        val LOG: Logger = Logger.getLogger(IdempotencyPruner::class.java)
    }
}

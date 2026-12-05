package gg.grounds.reads

import gg.grounds.domain.LeaderboardRepository
import gg.grounds.rest.BoardSummaryResponse
import gg.grounds.rest.BoardsResponse
import gg.grounds.rest.LeaderboardEntryResponse
import gg.grounds.rest.TableEntryResponse
import gg.grounds.rest.TableResponse
import gg.grounds.rest.TopResponse
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Duration
import java.time.Instant
import org.jboss.logging.Logger

/** Only shared public reads. Season selection for writes and personal reads stays uncached. */
@ApplicationScoped
class LeaderboardReads
@Inject
constructor(
    private val repo: LeaderboardRepository,
    private val registry: MeterRegistry,
    private val worker: ReadCacheWorker,
) {
    private data class TopKey(val board: String, val season: String?, val limit: Int)

    private data class TableKey(
        val board: String,
        val season: String?,
        val metrics: List<String>,
        val limit: Int,
    )

    private fun <K, V> cache(name: String, freshSeconds: Long, capacity: Int) =
        ReadCache<K, V>(
            Duration.ofSeconds(freshSeconds),
            Duration.ofSeconds(180),
            capacity,
            worker,
            observe = { outcome ->
                registry
                    .counter("leaderboard.read.cache.events", "cache", name, "outcome", outcome)
                    .increment()
            },
            onFailure = { error ->
                LOG.warnf(
                    error,
                    "Leaderboard cache refresh failed (cache=%s, reason=%s)",
                    name,
                    error.javaClass.simpleName,
                )
            },
        )

    private val boards = cache<String, BoardsResponse>("boards", 30, 1)
    private val tops = cache<TopKey, TopResponse>("top", 15, 128)
    private val tables = cache<TableKey, TableResponse>("table", 15, 128)

    fun boards(): BoardsResponse =
        boards.get("active") {
            BoardsResponse(
                repo.listBoards().map { BoardSummaryResponse(it.boardId, it.seasonId, it.players) }
            )
        }

    fun top(board: String, season: String?, limit: Int): TopResponse {
        fun load(): TopResponse {
            val resolved = season ?: repo.activeSeason(board)
            return TopResponse(
                repo.getTop(board, resolved, limit).map {
                    LeaderboardEntryResponse(
                        it.rank,
                        it.playerId.toString(),
                        it.score,
                        Instant.ofEpochMilli(it.lastUpdatedEpochMs).toString(),
                    )
                },
                resolved,
            )
        }
        // Preserve the internal legacy API's larger limits without retaining oversized snapshots.
        if (limit > 100 || board.length > 128 || (season?.length ?: 0) > 128) return load()
        return tops.get(TopKey(board, season, limit), ::load)
    }

    fun table(board: String, season: String?, metrics: List<String>, limit: Int): TableResponse {
        val selected = listOf(board) + metrics.filter { it != board }.distinct().sorted()
        fun load(): TableResponse {
            val resolved = season ?: repo.activeSeason(board)
            return TableResponse(
                board,
                resolved,
                selected,
                repo.getTable(board, resolved, selected, limit).map {
                    TableEntryResponse(it.rank, it.playerId.toString(), it.score, it.values.toMap())
                },
            )
        }
        if (selected.any { it.length > 128 } || (season?.length ?: 0) > 128) return load()
        return tables.get(TableKey(board, season, selected, limit), ::load)
    }

    fun invalidate() {
        boards.clear()
        tops.clear()
        tables.clear()
    }

    private companion object {
        val LOG: Logger = Logger.getLogger(LeaderboardReads::class.java)
    }
}

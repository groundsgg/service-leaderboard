package gg.grounds.persistence

import gg.grounds.domain.BoardSummary
import gg.grounds.domain.LeaderboardRepository
import gg.grounds.domain.PlayerBoard
import gg.grounds.domain.PlayerRank
import gg.grounds.domain.SeasonResetResult
import gg.grounds.domain.SubmitEffect
import gg.grounds.domain.SubmitMode
import gg.grounds.domain.SubmitOutcome
import gg.grounds.domain.TableEntry
import gg.grounds.domain.TopEntry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.sql.Connection
import java.util.UUID
import javax.sql.DataSource
import org.jboss.logging.Logger

@ApplicationScoped
class PostgresLeaderboardRepository @Inject constructor(private val dataSource: DataSource) :
    LeaderboardRepository {

    override fun activeSeason(boardId: String): String =
        dataSource.connection.use { c -> activeSeason(c, boardId) }

    private fun activeSeason(c: Connection, boardId: String): String =
        c.prepareStatement("SELECT season_id FROM leaderboard_active_seasons WHERE board_id = ?")
            .use { ps ->
                ps.setString(1, boardId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else DEFAULT_SEASON }
            }

    override fun submitScore(
        boardId: String,
        seasonId: String?,
        playerId: UUID,
        score: Long,
        mode: SubmitMode,
        idempotencyKey: String?,
        revision: Long?,
    ): SubmitOutcome {
        return dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val superseded =
                    revision != null && !advanceRevision(c, boardId, playerId, revision)
                // A waiting REPLACE must resolve the season after it acquires its revision lock.
                val season = seasonId ?: activeSeason(c, boardId)
                if (superseded) {
                    // The conflicting revision row remains locked until commit. Return the actual
                    // standing in the requested season, including rank zero after a season reset.
                    val current = playerScore(c, boardId, season, playerId)
                    val rank = current?.let { computeRank(c, boardId, season, it) } ?: 0
                    c.commit()
                    return@use SubmitOutcome(current ?: 0, rank, season, SubmitEffect.DEDUPLICATED)
                }
                // Claim the key in the same transaction as the revision and score write. A
                // concurrent submit with the same key blocks on the primary key until this one
                // commits and then claims nothing, so two deliveries of one event (the HTTP path
                // and the stream consumer, or two consumer replicas) can never both apply it. A
                // read-then-insert check could not promise that.
                if (
                    idempotencyKey != null &&
                        !claimIdempotency(
                            c,
                            idempotencyKey,
                            boardId,
                            playerId,
                            revisionFenced = revision != null,
                        )
                ) {
                    c.rollback()
                    val prior =
                        lookupIdempotency(c, idempotencyKey)
                            ?: error("idempotency key $idempotencyKey vanished after a conflict")
                    val rank = computeRank(c, boardId, season, prior)
                    c.commit()
                    return@use SubmitOutcome(prior, rank, season, SubmitEffect.DEDUPLICATED)
                }
                val updated =
                    applyMode(
                        c,
                        boardId,
                        season,
                        playerId,
                        score,
                        mode,
                        versioned = revision != null,
                    )
                val effective = updated ?: score
                if (idempotencyKey != null) {
                    recordEffectiveScore(c, idempotencyKey, effective)
                }
                val rank = computeRank(c, boardId, season, effective)
                c.commit()
                val effect =
                    if (updated == null) SubmitEffect.REVISION_ADVANCED else SubmitEffect.APPLIED
                SubmitOutcome(effective, rank, season, effect)
            } catch (e: Exception) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
            }
        }
    }

    override fun getTop(boardId: String, seasonId: String, limit: Int): List<TopEntry> =
        dataSource.connection.use { c ->
            c.prepareStatement(
                    """
                    SELECT player_id, score, last_updated
                    FROM leaderboard_entries
                    WHERE board_id = ? AND season_id = ?
                    ORDER BY score DESC, last_updated ASC, player_id ASC
                    LIMIT ?
                    """
                        .trimIndent()
                )
                .use { ps ->
                    ps.setString(1, boardId)
                    ps.setString(2, seasonId)
                    ps.setInt(3, limit)
                    ps.executeQuery().use { rs ->
                        val out = ArrayList<TopEntry>(limit)
                        var rank = 1
                        while (rs.next()) {
                            out.add(
                                TopEntry(
                                    rank = rank++,
                                    playerId = rs.getObject("player_id", UUID::class.java),
                                    score = rs.getLong("score"),
                                    lastUpdatedEpochMs = rs.getTimestamp("last_updated").time,
                                )
                            )
                        }
                        out
                    }
                }
        }

    override fun getTable(
        boardId: String,
        seasonId: String,
        metrics: List<String>,
        limit: Int,
    ): List<TableEntry> =
        dataSource.connection.use { c ->
            c.prepareStatement(
                    """
                    WITH top AS (
                        SELECT player_id, score,
                               ROW_NUMBER() OVER (ORDER BY score DESC, last_updated ASC, player_id ASC) AS rank
                        FROM leaderboard_entries
                        WHERE board_id = ? AND season_id = ?
                        ORDER BY score DESC, last_updated ASC, player_id ASC
                        LIMIT ?
                    )
                    SELECT t.player_id, t.score, t.rank, m.board_id AS metric, e.score AS metric_score
                    FROM top t CROSS JOIN unnest(?::text[]) m(board_id)
                    LEFT JOIN leaderboard_entries e
                      ON e.player_id = t.player_id AND e.board_id = m.board_id AND e.season_id = ?
                    ORDER BY t.rank, m.board_id
                    """
                        .trimIndent()
                )
                .use { ps ->
                    val metricArray = c.createArrayOf("text", metrics.toTypedArray())
                    try {
                        ps.setString(1, boardId)
                        ps.setString(2, seasonId)
                        ps.setInt(3, limit)
                        ps.setArray(4, metricArray)
                        ps.setString(5, seasonId)
                        ps.executeQuery().use { rs ->
                            val rows = linkedMapOf<UUID, TableEntry>()
                            val values = mutableMapOf<UUID, MutableMap<String, Long?>>()
                            while (rs.next()) {
                                val id = rs.getObject("player_id", UUID::class.java)
                                val metricsForPlayer = values.getOrPut(id) { linkedMapOf() }
                                rows.getOrPut(id) {
                                    TableEntry(
                                        rs.getInt("rank"),
                                        id,
                                        rs.getLong("score"),
                                        metricsForPlayer,
                                    )
                                }
                                val value = rs.getLong("metric_score")
                                val metricValue = if (rs.wasNull()) null else value
                                metricsForPlayer[rs.getString("metric")] = metricValue
                            }
                            rows.values.toList()
                        }
                    } finally {
                        metricArray.free()
                    }
                }
        }

    override fun getPlayerRank(boardId: String, seasonId: String, playerId: UUID): PlayerRank? =
        dataSource.connection.use { c ->
            // Two queries: read the player's score, then count how many
            // entries beat it. Single-pass with a window function would
            // be cleaner but Postgres optimises this pattern well with
            // the (board, season, score DESC) index.
            val score = playerScore(c, boardId, seasonId, playerId) ?: return null

            val rank = computeRank(c, boardId, seasonId, score)
            PlayerRank(rank = rank, score = score)
        }

    override fun getPlayerBoards(playerId: UUID, seasonId: String?): List<PlayerBoard> =
        dataSource.connection.use { c ->
            // Rank as in getPlayerRank (ties share a rank), one correlated count per board the
            // player is on. A player is on a handful of boards, each count an index range scan.
            c.prepareStatement(
                    """
                    SELECT e.board_id, e.season_id, e.score,
                           (SELECT COUNT(*) + 1 FROM leaderboard_entries o
                            WHERE o.board_id = e.board_id AND o.season_id = e.season_id
                              AND o.score > e.score) AS rank
                    FROM leaderboard_entries e
                    LEFT JOIN leaderboard_active_seasons a ON a.board_id = e.board_id
                    WHERE e.player_id = ? AND e.season_id = COALESCE(?, a.season_id, '$DEFAULT_SEASON')
                    ORDER BY e.board_id
                    """
                        .trimIndent()
                )
                .use { ps ->
                    ps.setObject(1, playerId)
                    ps.setString(2, seasonId)
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    PlayerBoard(
                                        boardId = rs.getString("board_id"),
                                        seasonId = rs.getString("season_id"),
                                        rank = rs.getInt("rank"),
                                        score = rs.getLong("score"),
                                    )
                                )
                            }
                        }
                    }
                }
        }

    override fun listBoards(): List<BoardSummary> =
        dataSource.connection.use { c ->
            c.prepareStatement(
                    """
                    SELECT e.board_id, e.season_id, COUNT(*) AS players
                    FROM leaderboard_entries e
                    LEFT JOIN leaderboard_active_seasons a ON a.board_id = e.board_id
                    WHERE e.season_id = COALESCE(a.season_id, '$DEFAULT_SEASON')
                    GROUP BY e.board_id, e.season_id
                    ORDER BY e.board_id
                    """
                        .trimIndent()
                )
                .use { ps ->
                    ps.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) {
                                add(
                                    BoardSummary(
                                        boardId = rs.getString("board_id"),
                                        seasonId = rs.getString("season_id"),
                                        players = rs.getInt("players"),
                                    )
                                )
                            }
                        }
                    }
                }
        }

    override fun seasonReset(
        boardId: String,
        closingSeasonId: String,
        newSeasonId: String,
    ): SeasonResetResult =
        dataSource.connection.use { c ->
            c.autoCommit = false
            try {
                val current = activeSeason(c, boardId)
                if (current != closingSeasonId) {
                    // Already rolled past closingSeasonId — no-op.
                    c.commit()
                    return@use SeasonResetResult(closed = false, archivedEntries = 0)
                }

                // The old season's rows stay in leaderboard_entries (they're
                // already keyed by season_id). All we do is advance the
                // active-season pointer. Archiving here means logically
                // making the new season "current" — historical reads keep
                // working by passing the closed season_id explicitly.
                val archived =
                    c.prepareStatement(
                            "SELECT COUNT(*) FROM leaderboard_entries WHERE board_id = ? AND season_id = ?"
                        )
                        .use { ps ->
                            ps.setString(1, boardId)
                            ps.setString(2, closingSeasonId)
                            ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                        }

                c.prepareStatement(
                        """
                        INSERT INTO leaderboard_active_seasons (board_id, season_id)
                        VALUES (?, ?)
                        ON CONFLICT (board_id) DO UPDATE SET season_id = EXCLUDED.season_id, rolled_at = NOW()
                        """
                            .trimIndent()
                    )
                    .use { ps ->
                        ps.setString(1, boardId)
                        ps.setString(2, newSeasonId)
                        ps.executeUpdate()
                    }
                c.commit()
                SeasonResetResult(closed = true, archivedEntries = archived)
            } catch (e: Exception) {
                c.rollback()
                throw e
            } finally {
                c.autoCommit = true
            }
        }

    private fun advanceRevision(
        c: Connection,
        boardId: String,
        playerId: UUID,
        revision: Long,
    ): Boolean =
        c.prepareStatement(
                """INSERT INTO leaderboard_score_revisions (board_id, player_id, revision) VALUES (?, ?, ?)
               ON CONFLICT (board_id, player_id) DO UPDATE SET revision = EXCLUDED.revision
               WHERE leaderboard_score_revisions.revision < EXCLUDED.revision"""
            )
            .use { ps ->
                ps.setString(1, boardId)
                ps.setObject(2, playerId)
                ps.setLong(3, revision)
                ps.executeUpdate() == 1
            }

    private fun playerScore(
        c: Connection,
        boardId: String,
        seasonId: String,
        playerId: UUID,
    ): Long? =
        c.prepareStatement(
                "SELECT score FROM leaderboard_entries WHERE board_id = ? AND season_id = ? AND player_id = ?"
            )
            .use { ps ->
                ps.setString(1, boardId)
                ps.setString(2, seasonId)
                ps.setObject(3, playerId)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }

    private fun applyMode(
        c: Connection,
        boardId: String,
        seasonId: String,
        playerId: UUID,
        score: Long,
        mode: SubmitMode,
        versioned: Boolean,
    ): Long? {
        val replaceCondition =
            if (versioned) "WHERE leaderboard_entries.score <> EXCLUDED.score" else ""
        val sql =
            when (mode) {
                SubmitMode.REPLACE ->
                    """
                INSERT INTO leaderboard_entries (board_id, season_id, player_id, score, last_updated)
                VALUES (?, ?, ?, ?, NOW())
                ON CONFLICT (board_id, season_id, player_id) DO UPDATE
                SET score = EXCLUDED.score, last_updated = NOW()
                $replaceCondition
                RETURNING score
            """
                SubmitMode.ACCUMULATE ->
                    """
                INSERT INTO leaderboard_entries (board_id, season_id, player_id, score, last_updated)
                VALUES (?, ?, ?, ?, NOW())
                ON CONFLICT (board_id, season_id, player_id) DO UPDATE
                SET score = leaderboard_entries.score + EXCLUDED.score, last_updated = NOW()
                RETURNING score
            """
                SubmitMode.MAX ->
                    """
                INSERT INTO leaderboard_entries (board_id, season_id, player_id, score, last_updated)
                VALUES (?, ?, ?, ?, NOW())
                ON CONFLICT (board_id, season_id, player_id) DO UPDATE
                SET score = GREATEST(leaderboard_entries.score, EXCLUDED.score),
                    last_updated = CASE WHEN EXCLUDED.score > leaderboard_entries.score THEN NOW() ELSE leaderboard_entries.last_updated END
                RETURNING score
            """
            }
        return c.prepareStatement(sql.trimIndent()).use { ps ->
            ps.setString(1, boardId)
            ps.setString(2, seasonId)
            ps.setObject(3, playerId)
            ps.setLong(4, score)
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getLong(1)
                else {
                    check(versioned && mode == SubmitMode.REPLACE) {
                        "score write did not return a row"
                    }
                    null // The existing row already held this versioned REPLACE value.
                }
            }
        }
    }

    private fun computeRank(c: Connection, boardId: String, seasonId: String, score: Long): Int =
        c.prepareStatement(
                "SELECT COUNT(*) + 1 FROM leaderboard_entries WHERE board_id = ? AND season_id = ? AND score > ?"
            )
            .use { ps ->
                ps.setString(1, boardId)
                ps.setString(2, seasonId)
                ps.setLong(3, score)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }

    private fun lookupIdempotency(c: Connection, key: String): Long? =
        c.prepareStatement(
                "SELECT effective_score FROM leaderboard_submit_idempotency WHERE idempotency_key = ?"
            )
            .use { ps ->
                ps.setString(1, key)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else null }
            }

    /** True when this transaction now owns [key]; false when an earlier submit already did. */
    private fun claimIdempotency(
        c: Connection,
        key: String,
        boardId: String,
        playerId: UUID,
        revisionFenced: Boolean,
    ) =
        c.prepareStatement(
                """
                INSERT INTO leaderboard_submit_idempotency
                    (idempotency_key, board_id, player_id, effective_score, revision_fenced)
                VALUES (?, ?, ?, 0, ?)
                ON CONFLICT (idempotency_key) DO NOTHING
                """
                    .trimIndent()
            )
            .use { ps ->
                ps.setString(1, key)
                ps.setString(2, boardId)
                ps.setObject(3, playerId)
                ps.setBoolean(4, revisionFenced)
                ps.executeUpdate() == 1
            }

    private fun recordEffectiveScore(c: Connection, key: String, effectiveScore: Long) {
        c.prepareStatement(
                "UPDATE leaderboard_submit_idempotency SET effective_score = ? WHERE idempotency_key = ?"
            )
            .use { ps ->
                ps.setLong(1, effectiveScore)
                ps.setString(2, key)
                ps.executeUpdate()
            }
    }

    companion object {
        private val LOG = Logger.getLogger(PostgresLeaderboardRepository::class.java)
        /** Default season name applied to boards that have never been reset. */
        private const val DEFAULT_SEASON = "s0"
    }
}

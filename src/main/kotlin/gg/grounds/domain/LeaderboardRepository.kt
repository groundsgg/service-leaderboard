package gg.grounds.domain

import java.util.UUID

/**
 * Domain port. Implementation in `persistence` package backs this with Postgres; tests can swap a
 * fake. Idempotency, season-resolution and rank-computation all happen below this interface so each
 * transport adapter stays a thin translator.
 */
interface LeaderboardRepository {

    /**
     * Resolve the currently-active season for a board. Returns the default season ("s0") for boards
     * that have never been reset.
     */
    fun activeSeason(boardId: String): String

    /**
     * Apply a score submission. Honours [mode] (REPLACE / ACCUMULATE / MAX) and idempotency-keys
     * (same key within the configured window → returns the previously-computed outcome). A null
     * season uses the active season after the transaction acquires any revision lock.
     */
    fun submitScore(
        boardId: String,
        seasonId: String?,
        playerId: UUID,
        score: Long,
        mode: SubmitMode,
        idempotencyKey: String?,
        revision: Long? = null,
    ): SubmitOutcome

    /**
     * Top N entries on a board for a given season, ranked DESC by score. Rank field on each entry
     * is 1-indexed and reflects the position within the returned slice — equivalent to global rank
     * when querying from rank 1.
     */
    fun getTop(boardId: String, seasonId: String, limit: Int): List<TopEntry>

    /** Primary top rows and complete same-season comparison scores in one database snapshot. */
    fun getTable(
        boardId: String,
        seasonId: String,
        metrics: List<String>,
        limit: Int,
    ): List<TableEntry>

    /**
     * Single-player rank + score on a board. Null when the player has no entry for that (board,
     * season).
     */
    fun getPlayerRank(boardId: String, seasonId: String, playerId: UUID): PlayerRank?

    /**
     * Every board [playerId] has an entry on, with rank and score. Each board is read in its own
     * active season unless [seasonId] pins one season for all of them. Sorted by board id.
     */
    fun getPlayerBoards(playerId: UUID, seasonId: String?): List<PlayerBoard>

    /** Every board with at least one entry in its active season, with how many players it ranks. */
    fun listBoards(): List<BoardSummary>

    /**
     * Roll the active season forward. Idempotent: if [closingSeasonId] is already closed (active
     * season != closingSeasonId), returns `closed=false` without touching state.
     */
    fun seasonReset(
        boardId: String,
        closingSeasonId: String,
        newSeasonId: String,
    ): SeasonResetResult
}

enum class SubmitEffect {
    APPLIED,
    REVISION_ADVANCED,
    DEDUPLICATED,
}

data class SubmitOutcome(
    val effectiveScore: Long,
    val rank: Int,
    val seasonId: String,
    val effect: SubmitEffect,
)

data class TopEntry(
    val rank: Int,
    val playerId: UUID,
    val score: Long,
    val lastUpdatedEpochMs: Long,
)

data class PlayerRank(val rank: Int, val score: Long)

data class PlayerBoard(val boardId: String, val seasonId: String, val rank: Int, val score: Long)

data class BoardSummary(val boardId: String, val seasonId: String, val players: Int)

data class SeasonResetResult(val closed: Boolean, val archivedEntries: Int)

data class TableEntry(
    val rank: Int,
    val playerId: UUID,
    val score: Long,
    val values: Map<String, Long?>,
)

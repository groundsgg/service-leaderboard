package gg.grounds.reads

import gg.grounds.domain.*
import gg.grounds.rest.*
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.UUID
import java.util.concurrent.Executor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LeaderboardReadsTest {
    private val source = Source()
    private val registry = SimpleMeterRegistry()
    private val reads = LeaderboardReads(source, registry, ReadCacheWorker(Executor { it.run() }))

    @Test
    fun `board overview is shared until invalidation`() {
        assertEquals(7, reads.boards().boards.single().players)
        source.players = 8
        assertEquals(7, reads.boards().boards.single().players)
        assertEquals(1, source.boardReads)
        reads.invalidate()
        assertEquals(8, reads.boards().boards.single().players)
    }

    @Test
    fun `implicit season is resolved only inside a shared top read`() {
        assertEquals("s0", reads.top("duel", null, 100).seasonId)
        source.season = "s1"
        assertEquals("s0", reads.top("duel", null, 100).seasonId)
        assertEquals(1, source.seasonReads)
        reads.invalidate()
        assertEquals("s1", reads.top("duel", null, 100).seasonId)
    }

    @Test
    fun `table keys normalize metrics but isolate season and limit`() {
        val first = reads.table("duel", "s0", listOf("duel", "duel.wins", "duel.games"), 100)
        val again = reads.table("duel", "s0", listOf("duel.games", "duel.wins", "duel"), 100)
        assertEquals(first, again)
        assertEquals(1, source.tableReads)
        assertEquals("s1", reads.table("duel", "s1", listOf("duel"), 100).seasonId)
        reads.table("duel", "s0", listOf("duel"), 50)
        assertEquals(3, source.tableReads)
    }

    @Test
    fun `legacy large top reads preserve their limit without filling the cache`() {
        reads.top("duel", "s0", 1000)
        reads.top("duel", "s0", 1000)
        assertEquals(2, source.topReads)
        assertEquals(1000, source.lastLimit)
    }

    @Test
    fun `cached public reads never supply the season for a score write`() {
        val resource = LeaderboardResource(source, 1000, reads)
        resource.top("duel", 100, null)
        source.season = "s1"
        resource.submitScore("duel", SubmitScoreRequest(PLAYER.toString(), 9, "REPLACE"))
        assertEquals("s1", source.writtenSeason)
    }

    @Test
    fun `unavailable reads have a retryable sanitized response`() {
        val response =
            ReadUnavailableMapper()
                .toResponse(ReadUnavailableException(IllegalStateException("private failure")))
        assertEquals(503, response.status)
        assertEquals("5", response.getHeaderString("Retry-After"))
        assertFalse(response.entity.toString().contains("private failure"))
    }

    private class Source : LeaderboardRepository {
        var players = 7
        var season = "s0"
        var boardReads = 0
        var seasonReads = 0
        var tableReads = 0
        var topReads = 0
        var lastLimit = 0
        var writtenSeason: String? = null

        override fun activeSeason(boardId: String): String {
            seasonReads++
            return season
        }

        override fun listBoards(): List<BoardSummary> {
            boardReads++
            return listOf(BoardSummary("duel", season, players))
        }

        override fun getTop(boardId: String, seasonId: String, limit: Int): List<TopEntry> {
            topReads++
            lastLimit = limit
            return emptyList()
        }

        override fun getTable(
            boardId: String,
            seasonId: String,
            metrics: List<String>,
            limit: Int,
        ): List<TableEntry> {
            tableReads++
            return emptyList()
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
            val resolved = seasonId ?: activeSeason(boardId)
            writtenSeason = resolved
            return SubmitOutcome(score, 1, resolved, SubmitEffect.APPLIED)
        }

        override fun getPlayerRank(boardId: String, seasonId: String, playerId: UUID): PlayerRank? =
            null

        override fun getPlayerBoards(playerId: UUID, seasonId: String?): List<PlayerBoard> =
            emptyList()

        override fun seasonReset(
            boardId: String,
            closingSeasonId: String,
            newSeasonId: String,
        ): SeasonResetResult {
            season = newSeasonId
            return SeasonResetResult(true, 7)
        }
    }

    private companion object {
        val PLAYER: UUID = UUID.fromString("00000000-0000-4000-8000-000000000001")
    }
}

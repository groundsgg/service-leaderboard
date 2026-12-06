package gg.grounds.events

import gg.grounds.domain.LeaderboardRepository
import gg.grounds.domain.SubmitEffect
import gg.grounds.domain.SubmitMode
import gg.grounds.persistence.IdempotencyPruner
import gg.grounds.persistence.PostgresLeaderboardRepository
import gg.grounds.rest.LeaderboardResource
import gg.grounds.rest.SubmitScoreRequest
import gg.grounds.rest.SubmitScoreResponse
import gg.grounds.support.TestInfra
import gg.grounds.support.rankingReads
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.nats.client.Connection
import io.nats.client.Nats
import io.nats.client.api.AckPolicy
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.api.DiscardPolicy
import io.nats.client.api.RetentionPolicy
import io.nats.client.api.StorageType
import io.nats.client.api.StreamConfiguration
import io.nats.client.impl.Headers
import java.sql.Connection as JdbcConnection
import java.sql.PreparedStatement
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * The stream consumer and the ledger against a real JetStream and a real Postgres: these are the
 * failure modes the move to an asynchronous score path has to survive.
 */
class ScoreStreamIT {

    private lateinit var dataSource: DataSource
    private lateinit var repo: LeaderboardRepository
    private lateinit var nats: Connection
    private val stream = "SCORE_DELIVERY_TEST_${UUID.randomUUID().toString().take(8)}"
    private val legacyStream = "SCORE_LEGACY_TEST_${UUID.randomUUID().toString().take(8)}"
    private val registry = SimpleMeterRegistry()

    @BeforeEach
    fun setUp() {
        dataSource = TestInfra.freshLeaderboardSchema()
        repo = PostgresLeaderboardRepository(dataSource)
        nats = Nats.connect(TestInfra.natsUrl)
        // Production provisions the stream from grounds-pulumi; the test makes an equivalent one.
        nats
            .jetStreamManagement()
            .addStream(
                StreamConfiguration.builder()
                    .name(stream)
                    .subjects(ScoreDeliveryStream.SUBJECT)
                    .retentionPolicy(RetentionPolicy.WorkQueue)
                    .discardPolicy(DiscardPolicy.New)
                    .storageType(StorageType.File)
                    .maxBytes(128 * 1024 * 1024L)
                    .build()
            )
    }

    @AfterEach
    fun tearDown() {
        nats.jetStreamManagement().deleteStream(stream)
        nats.close()
    }

    private fun consumer(
        repository: LeaderboardRepository = repo,
        retryDelay: Duration = Duration.ofMillis(200),
    ) =
        ScoreStreamConsumer(
            nats = NatsConnector(TestInfra.natsUrl),
            resource =
                LeaderboardResource(
                    repository,
                    topLimitCap = 1000,
                    reads = rankingReads(repository),
                ),
            json = jacksonObjectMapper(),
            registry = registry,
            enabled = true,
            stream = stream,
            durable = "leaderboard-writer",
            batchSize = 50,
            retryDelay = retryDelay,
            legacyStream = legacyStream,
        )

    private fun publish(
        board: String,
        player: UUID,
        score: Long,
        mode: String,
        key: String?,
        msgId: String,
        revision: Long? = 1,
        prefix: String = ScoreDeliveryStream.PREFIX,
    ) {
        val body =
            jacksonObjectMapper()
                .writeValueAsBytes(
                    SubmitScoreRequest(
                        player.toString(),
                        score,
                        mode,
                        idempotencyKey = key,
                        revision = revision,
                    )
                )
        nats.jetStream().publish("$prefix$board", Headers().add("Nats-Msg-Id", msgId), body)
    }

    private fun score(board: String, player: UUID): Long? =
        repo.getPlayerRank(board, "s0", player)?.score

    private fun drainUntilIdle(
        consumer: ScoreStreamConsumer,
        timeout: Duration = Duration.ofSeconds(10),
    ) {
        val deadline = System.nanoTime() + timeout.toNanos()
        var idle = 0
        while (System.nanoTime() < deadline && idle < 3) {
            if (consumer.drain() == 0) idle++ else idle = 0
        }
    }

    /** Pause a real JDBC writer immediately before a chosen statement acquires its locks. */
    private fun beforeSql(prefix: String, action: () -> Unit): LeaderboardRepository {
        val wrapped =
            object : DataSource by dataSource {
                override fun getConnection(): JdbcConnection {
                    val connection = dataSource.connection
                    return object : JdbcConnection by connection {
                        override fun prepareStatement(sql: String): PreparedStatement {
                            if (sql.trimStart().startsWith(prefix)) action()
                            return connection.prepareStatement(sql)
                        }
                    }
                }
            }
        return PostgresLeaderboardRepository(wrapped)
    }

    @Test
    fun `held implicit HTTP write resolves the active season after the earlier stream revision`() {
        val player = UUID.randomUUID()
        val atRevision = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val paused =
            beforeSql("INSERT INTO leaderboard_score_revisions") {
                atRevision.countDown()
                check(resume.await(15, TimeUnit.SECONDS))
            }
        val http = LeaderboardResource(paused, 1000, rankingReads(paused))
        Executors.newSingleThreadExecutor().use { pool ->
            val newer =
                pool.submit<SubmitScoreResponse> {
                    http.submitScore(
                        "duel",
                        SubmitScoreRequest(
                            player.toString(),
                            210,
                            "REPLACE",
                            idempotencyKey = "new",
                            revision = 2,
                        ),
                    )
                }
            try {
                check(atRevision.await(10, TimeUnit.SECONDS))
                check(repo.seasonReset("duel", "s0", "s1").closed)
                publish("duel", player, 450, "REPLACE", "old", "old", revision = 1)
                drainUntilIdle(consumer())
                assertEquals(450L, repo.getPlayerRank("duel", "s1", player)?.score)
            } finally {
                resume.countDown()
            }
            val response = newer.get(10, TimeUnit.SECONDS)
            assertEquals(210L, repo.getPlayerRank("duel", "s1", player)?.score)
            assertEquals("s1", response.seasonId)
            assertEquals(null, repo.getPlayerRank("duel", "s0", player))
        }
    }

    @Test
    fun `equal score advances revision without moving tied players or counting a score change`() {
        val player = UUID.randomUUID()
        val tied = UUID.randomUUID()
        repo.submitScore("duel", "s0", player, 42, SubmitMode.REPLACE, "initial", 1)
        repo.submitScore("duel", "s0", tied, 42, SubmitMode.REPLACE, "tie", 1)
        dataSource.connection.use { c ->
            c.prepareStatement(
                    "UPDATE leaderboard_entries SET last_updated = CASE WHEN player_id = ? THEN timestamp '2000-01-01' ELSE timestamp '2001-01-01' END"
                )
                .use {
                    it.setObject(1, player)
                    it.executeUpdate()
                }
        }
        val before = repo.getTop("duel", "s0", 2)
        assertEquals(listOf(player, tied), before.map { it.playerId })

        publish("duel", player, 42, "REPLACE", "same-value", "new", revision = 3)
        publish("duel", player, 99, "REPLACE", "late", "late", revision = 2)
        drainUntilIdle(consumer())

        assertEquals(before, repo.getTop("duel", "s0", 2), "tie order and timestamps must survive")
        assertEquals(
            42L,
            dataSource.connection.use { c ->
                c.createStatement().use { q ->
                    q.executeQuery(
                            "SELECT effective_score FROM leaderboard_submit_idempotency WHERE idempotency_key = 'same-value'"
                        )
                        .use {
                            check(it.next())
                            it.getLong(1)
                        }
                }
            },
        )
        assertEquals(
            1.0,
            registry
                .counter("leaderboard.consumer.messages", "outcome", "revision_advanced")
                .count(),
        )
        assertEquals(
            0.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "applied").count(),
        )
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "deduplicated").count(),
        )

        repo.submitScore("duel", "s0", player, 42, SubmitMode.REPLACE, "legacy")
        assertEquals(listOf(tied, player), repo.getTop("duel", "s0", 2).map { it.playerId })
    }

    @Test
    fun `a failed older replace redelivered after a newer write cannot roll the board back`() {
        val player = UUID.randomUUID()
        val http = LeaderboardResource(repo, topLimitCap = 1000, reads = rankingReads(repo))
        var failOlder = true
        val racing =
            beforeSql("INSERT INTO leaderboard_score_revisions") {
                if (failOlder) {
                    failOlder = false
                    val newer =
                        SubmitScoreRequest(
                            player.toString(),
                            210,
                            "REPLACE",
                            idempotencyKey = "new",
                            revision = 2,
                        )
                    http.submitScore("duel", newer)
                    check(score("duel", player) == 210L)
                    throw IllegalStateException("earlier score transaction interrupted")
                }
            }
        publish("duel", player, 450, "REPLACE", "old", "old", revision = 1)
        drainUntilIdle(consumer(racing))
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "retry").count(),
        )
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "deduplicated").count(),
        )
        assertEquals(210L, score("duel", player), "the redelivery must preserve the newer score")
    }

    @Test
    fun `revision survives event key pruning, duplicate delivery and season rollover`() {
        val player = UUID.randomUUID()
        val consumer = consumer()
        publish("duel", player, 90, "REPLACE", "accepted", "a", revision = 8)
        drainUntilIdle(consumer)
        repo.seasonReset("duel", "s0", "s1")
        val duplicate =
            repo.submitScore("duel", "s1", player, 90, SubmitMode.REPLACE, "accepted", 8)
        assertEquals(
            0,
            duplicate.rank,
            "a versioned duplicate after reset has no active-season rank",
        )

        dataSource.connection.use { c ->
            c.createStatement().use {
                it.executeUpdate(
                    "UPDATE leaderboard_submit_idempotency SET seen_at = now() - interval '9 days'"
                )
            }
        }
        assertEquals(1, IdempotencyPruner(dataSource, Duration.ofDays(8), true).prune())
        publish("duel", player, 90, "REPLACE", "accepted", "republished", revision = 8)
        publish("duel", player, 300, "REPLACE", "older", "late", revision = 7)
        drainUntilIdle(consumer)
        assertEquals(null, repo.getPlayerRank("duel", "s1", player))
        assertEquals(90L, score("duel", player))
        assertEquals(
            2.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "deduplicated").count(),
        )

        publish("duel", player, 20, "REPLACE", "next", "next", revision = 9)
        drainUntilIdle(consumer)
        assertEquals(20L, repo.getPlayerRank("duel", "s1", player)?.score)
        assertEquals(90L, score("duel", player))
    }

    @Test
    fun `concurrent distinct revision writes preserve the highest revision for each board`() {
        val player = UUID.randomUUID()
        val start = CountDownLatch(1)
        Executors.newFixedThreadPool(4).use { pool ->
            val futures =
                (1L..16L).map { revision ->
                    pool.submit {
                        start.await()
                        repo.submitScore(
                            "duel",
                            "s0",
                            player,
                            -revision,
                            SubmitMode.REPLACE,
                            "r$revision",
                            revision,
                        )
                    }
                }
            start.countDown()
            futures.forEach { it.get(10, TimeUnit.SECONDS) }
        }
        assertEquals(-16L, score("duel", player))
        repo.submitScore("other", "s0", player, 5, SubmitMode.REPLACE, "different-board", 1)
        assertEquals(5L, score("other", player))
    }

    @Test
    fun `headers only durable at first bind preserves work until repaired`() =
        assertHeadersOnlyRecovery(false)

    @Test
    fun `headers only durable after binding preserves work until repaired`() =
        assertHeadersOnlyRecovery(true)

    @Test
    fun `headers only change between pulls retains the stripped delivery`() {
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        var changePending = true
        val changing =
            beforeSql("INSERT INTO leaderboard_score_revisions") {
                if (changePending) {
                    changePending = false
                    configureHeadersOnly(true)
                }
            }
        val worker = consumer(changing, Duration.ofSeconds(2))
        publish("headers", first, 17, "REPLACE", "first", "first")
        publish("headers", second, 42, "REPLACE", "second", "second")
        assertEquals(2, worker.drain())
        assertEquals(17L, score("headers", first))
        assertEquals(null, score("headers", second))
        assertEquals(1L, nats.jetStreamManagement().getStreamInfo(stream).streamState.msgCount)
        assertEquals(
            0.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "invalid").count(),
        )
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "retry").count(),
        )
        configureHeadersOnly(false)
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        while (score("headers", second) == null && System.nanoTime() < deadline) worker.drain()
        assertEquals(42L, score("headers", second))
        assertEquals(0L, nats.jetStreamManagement().getStreamInfo(stream).streamState.msgCount)
    }

    private fun configureHeadersOnly(enabled: Boolean) {
        nats
            .jetStreamManagement()
            .addOrUpdateConsumer(
                stream,
                ConsumerConfiguration.builder()
                    .durable("leaderboard-writer")
                    .filterSubject(ScoreDeliveryStream.SUBJECT)
                    .ackPolicy(AckPolicy.Explicit)
                    .ackWait(Duration.ofSeconds(30))
                    .maxAckPending(1)
                    .maxDeliver(-1)
                    .headersOnly(enabled)
                    .build(),
            )
    }

    private fun assertHeadersOnlyRecovery(previouslyBound: Boolean) {
        val worker = consumer()
        if (previouslyBound) assertEquals(0, worker.drain())
        configureHeadersOnly(true)
        val players = List(2) { UUID.randomUUID() }
        players.forEachIndexed { index, player ->
            publish("headers", player, 50L + index, "REPLACE", "key-$index", "id-$index")
        }
        assertEquals(2L, nats.jetStreamManagement().getStreamInfo(stream).streamState.msgCount)
        assertEquals(0, worker.drain())
        assertEquals(2L, nats.jetStreamManagement().getStreamInfo(stream).streamState.msgCount)
        val info = nats.jetStreamManagement().getConsumerInfo(stream, "leaderboard-writer")
        assertEquals(2L, info.numPending)
        assertEquals(0L, info.numAckPending)
        players.forEach { assertEquals(null, score("headers", it)) }
        assertEquals(
            0.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "invalid").count(),
        )
        configureHeadersOnly(false)
        assertEquals(2, worker.drain())
        players.forEachIndexed { index, player ->
            assertEquals(50L + index, score("headers", player))
        }
        assertEquals(0L, nats.jetStreamManagement().getStreamInfo(stream).streamState.msgCount)
    }

    @Test
    fun `a finite delivery cutoff or an unsafe stream never consumes a score`() {
        val js = nats.jetStreamManagement()
        val config = js.getStreamInfo(stream).configuration
        val worker = consumer()
        assertEquals(0, worker.drain()) // Bind the durable before its settings change.
        val player = UUID.randomUUID()
        publish("duel", player, 50, "REPLACE", "one", "one")
        js.updateStream(StreamConfiguration.builder(config).maxAge(Duration.ofDays(1)).build())
        assertEquals(0, worker.drain())
        js.updateStream(config)
        js.addOrUpdateConsumer(
            stream,
            io.nats.client.api.ConsumerConfiguration.builder()
                .durable("leaderboard-writer")
                .filterSubject(ScoreDeliveryStream.SUBJECT)
                .ackPolicy(io.nats.client.api.AckPolicy.Explicit)
                .maxAckPending(1)
                .ackWait(Duration.ofSeconds(30))
                .maxDeliver(1)
                .build(),
        )
        assertEquals(0, consumer().drain())
        assertEquals(0, worker.drain())
        assertEquals(null, score("duel", player))
        assertEquals(1L, js.getStreamInfo(stream).streamState.msgCount)
    }

    @Test
    fun `scores published while no consumer runs are buffered and drained later`() {
        val players = List(3) { UUID.randomUUID() }
        players.forEachIndexed { i, p -> publish("duel", p, 100L + i, "REPLACE", "m1:$p", "m1:$p") }

        drainUntilIdle(consumer())

        players.forEachIndexed { i, p -> assertEquals(100L + i, score("duel", p)) }
    }

    @Test
    fun `a duplicate delivery does not count twice, even on an accumulating board`() {
        val player = UUID.randomUUID()
        // Two different message ids, so the stream keeps both: this is the redelivery the
        // stream's own deduplication cannot catch (a publish retried after its window).
        val legacy = legacyStream
        val prefix = "leaderboard.score.submitted."
        val js = nats.jetStreamManagement()
        js.addStream(StreamConfiguration.builder().name(legacy).subjects("${prefix}>").build())
        try {
            publish(
                "wins",
                player,
                1,
                "ACCUMULATE",
                "m7:$player",
                "a",
                revision = null,
                prefix = prefix,
            )
            publish(
                "wins",
                player,
                1,
                "ACCUMULATE",
                "m7:$player",
                "b",
                revision = null,
                prefix = prefix,
            )
            publish("duel", player, 83, "REPLACE", "rating", "rated", revision = 2)
            val worker = consumer()
            drainUntilIdle(worker)
            assertEquals(83L, score("duel", player))
            assertEquals(2, worker.drainLegacy())
        } finally {
            js.deleteStream(legacy)
        }

        assertEquals(1L, score("wins", player))
        assertEquals(
            2.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "applied").count(),
        )
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "deduplicated").count(),
        )
    }

    @Test
    fun `a database failure is retried and applied once the database is back`() {
        val player = UUID.randomUUID()
        var failuresLeft = 2
        val flaky =
            beforeSql("INSERT INTO leaderboard_submit_idempotency") {
                if (failuresLeft-- > 0) throw IllegalStateException("database unreachable")
            }
        publish("duel", player, 42, "REPLACE", "m2:$player", "m2:$player")

        drainUntilIdle(consumer(flaky), Duration.ofSeconds(10))

        assertEquals(42L, score("duel", player))
        assertEquals(
            2.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "retry").count(),
        )
    }

    @Test
    fun `an invalid score is terminated and does not block the next one`() {
        val player = UUID.randomUUID()
        publish("duel", player, 5, "REPLACE", key = null, msgId = "no-key")
        publish("duel", player, 6, "REPLACE", "m3:$player", "m3:$player")

        drainUntilIdle(consumer())

        assertEquals(6L, score("duel", player))
        assertEquals(
            1.0,
            registry.counter("leaderboard.consumer.messages", "outcome", "invalid").count(),
        )
    }

    @Test
    fun `two concurrent submits with one key apply once`() {
        val player = UUID.randomUUID()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        repeat(8) {
            pool.submit {
                start.await()
                repo.submitScore("wins", "s0", player, 1, SubmitMode.ACCUMULATE, "m9:$player")
            }
        }
        start.countDown()
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.SECONDS)

        assertEquals(1L, score("wins", player))
    }

    @Test
    fun `the pruner removes only old version-fenced keys`() {
        val old = UUID.randomUUID()
        val recent = UUID.randomUUID()
        val legacy = UUID.randomUUID()
        repo.submitScore("duel", "s0", old, 1, SubmitMode.REPLACE, "old", revision = 1)
        repo.submitScore("duel", "s0", recent, 1, SubmitMode.REPLACE, "recent")
        repo.submitScore("wins", "s0", legacy, 1, SubmitMode.ACCUMULATE, "legacy")
        dataSource.connection.use { c ->
            c.createStatement().use {
                it.execute(
                    "UPDATE leaderboard_submit_idempotency SET seen_at = NOW() - INTERVAL '9 days' " +
                        "WHERE idempotency_key IN ('old', 'legacy')"
                )
            }
        }

        val removed = IdempotencyPruner(dataSource, Duration.ofDays(8), enabled = true).prune()

        assertEquals(1, removed)
        assertEquals(
            listOf("legacy", "recent"),
            dataSource.connection.use { c ->
                c.createStatement().use { s ->
                    s.executeQuery("SELECT idempotency_key FROM leaderboard_submit_idempotency")
                        .use { rs -> buildList { while (rs.next()) add(rs.getString(1)) }.sorted() }
                }
            },
        )
    }

    @Test
    fun `an aged unversioned accumulate retry remains deduplicated`() {
        val player = UUID.randomUUID()
        repo.submitScore("wins", "s0", player, 7, SubmitMode.ACCUMULATE, "lost-response")
        dataSource.connection.use { c ->
            c.createStatement().use {
                it.execute(
                    "UPDATE leaderboard_submit_idempotency SET seen_at = NOW() - INTERVAL '9 days' " +
                        "WHERE idempotency_key = 'lost-response'"
                )
            }
        }

        assertEquals(0, IdempotencyPruner(dataSource, Duration.ofDays(8), enabled = true).prune())
        val retry =
            repo.submitScore("wins", "s0", player, 7, SubmitMode.ACCUMULATE, "lost-response")
        assertEquals(7L, retry.effectiveScore)
        assertEquals(SubmitEffect.DEDUPLICATED, retry.effect)
        assertEquals(7L, score("wins", player))
    }
}

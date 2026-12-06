package gg.grounds.events

import gg.grounds.domain.SubmitEffect
import gg.grounds.rest.InvalidRequestException
import gg.grounds.rest.LeaderboardResource
import gg.grounds.rest.SubmitScoreRequest
import io.micrometer.core.instrument.MeterRegistry
import io.nats.client.JetStreamSubscription
import io.nats.client.Message
import io.nats.client.PullSubscribeOptions
import io.nats.client.api.AckPolicy
import io.nats.client.api.ConsumerConfiguration
import io.nats.client.support.NatsJetStreamConstants.MSG_SIZE_HDR
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import java.time.Duration
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import tools.jackson.databind.ObjectMapper

/**
 * Applies score submissions from the match score delivery work queue or the configured legacy
 * stream.
 *
 * A message is the HTTP submit body (`SubmitScoreRequest`) on the stream's board subject and goes
 * through the very same [LeaderboardResource.applyScore] the HTTP API uses, so both transports
 * agree on validation, season resolution and idempotency.
 *
 * Delivery is at-least-once, so every message must carry an idempotency key: a redelivery (a crash
 * between commit and ack, a duplicate publish) then deduplicates in the database instead of
 * counting twice. A message without one, or one that can never be applied, is terminated rather
 * than retried forever. A transient failure (the database) is redelivered after a delay.
 *
 * The durable limits in-flight work to one message. Versioned REPLACE writes are also fenced in
 * Postgres across retries, consumer replicas and the HTTP transport.
 */
@ApplicationScoped
class ScoreStreamConsumer
@Inject
constructor(
    private val nats: NatsConnector,
    private val resource: LeaderboardResource,
    private val json: ObjectMapper,
    private val registry: MeterRegistry,
    @param:ConfigProperty(name = "grounds.leaderboard.consumer.enabled")
    private val enabled: Boolean,
    @param:ConfigProperty(name = "grounds.leaderboard.consumer.stream") private val stream: String,
    @param:ConfigProperty(name = "grounds.leaderboard.consumer.durable")
    private val durable: String,
    @param:ConfigProperty(name = "grounds.leaderboard.consumer.batch-size")
    private val batchSize: Int,
    @param:ConfigProperty(name = "grounds.leaderboard.consumer.retry-delay")
    private val retryDelay: Duration,
    @param:ConfigProperty(
        name = "grounds.leaderboard.consumer.legacy-stream",
        defaultValue = LEGACY_STREAM,
    )
    private val legacyStream: String = LEGACY_STREAM,
) {

    enum class Outcome {
        APPLIED,
        REVISION_ADVANCED,
        DEDUPLICATED,
        INVALID,
        RETRY,
    }

    private class Lane(val stream: String, val legacy: Boolean) {
        val prefix = if (legacy) "leaderboard.score.submitted." else ScoreDeliveryStream.PREFIX
        val subjectFilter = "${prefix}>"
        @Volatile var subscription: JetStreamSubscription? = null
    }

    private val primary = Lane(stream, stream == legacyStream)
    private val legacy = Lane(legacyStream, true)

    @Scheduled(
        every = "{grounds.leaderboard.consumer.poll-interval}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun poll() {
        if (!enabled) return
        drain()
    }

    // Tournament wins still use the original stream. Separate bounded scheduler invocations
    // let either durable make progress when its counterpart is unavailable or continuously busy.
    @Scheduled(
        every = "{grounds.leaderboard.consumer.poll-interval}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    fun pollLegacy() {
        if (enabled && !primary.legacy) drainLegacy()
    }

    fun drainLegacy(): Int = drain(legacy)

    fun drain(): Int = drain(primary)

    private fun drain(lane: Lane): Int {
        val sub = subscription(lane) ?: return 0
        var handled = 0
        while (handled < batchSize) {
            val message =
                try {
                    sub.fetch(1, FETCH_TIMEOUT).firstOrNull()
                } catch (error: Exception) {
                    LOG.warnf(
                        error,
                        "Score fetch failed (stream=%s, durable=%s)",
                        lane.stream,
                        durable,
                    )
                    discardSubscription(lane)
                    return handled
                } ?: break
            process(lane, message)
            handled++
        }
        if (handled == 0 && lane.legacy) verifyConsumer(lane)
        return handled
    }

    /** Check the server's current durable before reusing a work-queue subscription. */
    private fun verifyConsumer(lane: Lane): Boolean {
        return try {
            val config =
                checkNotNull(nats.connection())
                    .jetStreamManagement()
                    .getConsumerInfo(lane.stream, durable)
                    .consumerConfiguration
            check(
                lane.legacy ||
                    (!config.isHeadersOnly &&
                        config.ackPolicy == AckPolicy.Explicit &&
                        config.maxDeliver == -1L &&
                        config.maxAckPending == 1L &&
                        config.filterSubjects == listOf(lane.subjectFilter))
            ) {
                "Incompatible score delivery consumer"
            }
            true
        } catch (error: Exception) {
            LOG.warnf(
                error,
                "Score durable unavailable (stream=%s, durable=%s)",
                lane.stream,
                durable,
            )
            discardSubscription(lane)
            false
        }
    }

    private fun discardSubscription(lane: Lane) {
        val old = lane.subscription
        lane.subscription = null
        if (old != null && old.isActive) old.unsubscribe()
    }

    private fun process(lane: Lane, message: Message) {
        val outcome =
            try {
                // A durable can change between the metadata check and a pull in the same batch.
                // JetStream preserves the original byte count when it omits the body.
                if (
                    message.data.isEmpty() &&
                        (message.headers?.getFirst(MSG_SIZE_HDR)?.toLongOrNull() ?: 0L) > 0
                ) {
                    LOG.warnf(
                        "Score delivery deferred (stream=%s, reason=body_omitted)",
                        lane.stream,
                    )
                    Outcome.RETRY
                } else {
                    handle(lane, message.subject, message.data)
                }
            } catch (error: Exception) {
                LOG.warnf(
                    error,
                    "Score submission failed, will retry (subject=%s)",
                    message.subject,
                )
                Outcome.RETRY
            }
        when (outcome) {
            Outcome.APPLIED,
            Outcome.REVISION_ADVANCED,
            Outcome.DEDUPLICATED -> message.ack()
            Outcome.INVALID -> message.term()
            Outcome.RETRY -> message.nakWithDelay(retryDelay)
        }
        registry
            .counter("leaderboard.consumer.messages", "outcome", outcome.name.lowercase())
            .increment()
    }

    /**
     * Applies one message. Throws on a transient failure (the caller redelivers); returns
     * [Outcome.INVALID] for anything a redelivery could not fix.
     */
    fun handle(subject: String, data: ByteArray): Outcome = handle(primary, subject, data)

    private fun handle(lane: Lane, subject: String, data: ByteArray): Outcome {
        val boardId = subject.removePrefix(lane.prefix)
        if (!subject.startsWith(lane.prefix) || boardId.isEmpty()) {
            LOG.errorf("Discarding a score on an unexpected subject (subject=%s)", subject)
            return Outcome.INVALID
        }
        val request =
            try {
                json.readValue(data, SubmitScoreRequest::class.java)
            } catch (error: Exception) {
                LOG.errorf(
                    "Discarding an unreadable score (subject=%s): %s",
                    subject,
                    error.message,
                )
                return Outcome.INVALID
            }
        if (!lane.legacy && request.revision == null) {
            LOG.errorf("Score delivery rejected (stream=%s, reason=missing_revision)", stream)
            return Outcome.INVALID
        }
        if (request.idempotencyKey.isNullOrBlank()) {
            LOG.errorf("Discarding a score without an idempotency key (subject=%s)", subject)
            return Outcome.INVALID
        }
        return try {
            when (resource.applyScore(boardId, request).effect) {
                SubmitEffect.APPLIED -> Outcome.APPLIED
                SubmitEffect.REVISION_ADVANCED -> Outcome.REVISION_ADVANCED
                SubmitEffect.DEDUPLICATED -> Outcome.DEDUPLICATED
            }
        } catch (error: InvalidRequestException) {
            LOG.errorf("Discarding an invalid score (subject=%s): %s", subject, error.message)
            Outcome.INVALID
        }
    }

    private fun subscription(lane: Lane): JetStreamSubscription? {
        val stream = lane.stream
        val connection = nats.connection() ?: return null
        return try {
            if (!lane.legacy) {
                check(
                    ScoreDeliveryStream.accepts(
                        connection.jetStreamManagement().getStreamInfo(stream).configuration,
                        stream,
                    )
                ) {
                    "Incompatible score delivery stream"
                }
            }
            lane.subscription?.let {
                return if (lane.legacy || verifyConsumer(lane)) it else null
            }
            val options =
                PullSubscribeOptions.builder()
                    .stream(stream)
                    .durable(durable)
                    .configuration(
                        ConsumerConfiguration.builder()
                            .headersOnly(false)
                            .ackPolicy(AckPolicy.Explicit)
                            .ackWait(ACK_WAIT)
                            .maxAckPending(1)
                            .maxDeliver(-1)
                            .build()
                    )
                    .build()
            connection.jetStream().subscribe(lane.subjectFilter, options).also {
                lane.subscription = it
                LOG.infof("Score consumer subscribed (stream=%s, durable=%s)", stream, durable)
            }
        } catch (error: Exception) {
            // Most likely the stream or this service's NATS user is not provisioned yet. The HTTP
            // API is unaffected; the next poll tries again.
            LOG.warnf(
                error,
                "Score subscription unavailable (stream=%s, durable=%s)",
                stream,
                durable,
            )
            null
        }
    }

    companion object {
        internal const val LEGACY_STREAM = "LEADERBOARD_SCORES"
        private val FETCH_TIMEOUT: Duration = Duration.ofMillis(500)
        private val ACK_WAIT: Duration = Duration.ofSeconds(30)
        private val LOG: Logger = Logger.getLogger(ScoreStreamConsumer::class.java)
    }
}

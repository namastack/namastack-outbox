package io.namastack.outbox.runtime

import io.namastack.outbox.processing.OutboxProcessingGroupSettings
import java.time.Duration

/**
 * Programmatic settings for one isolated outbox runtime.
 *
 * Unlike the Spring configuration-properties model, this type contains only effective runtime
 * settings. It is suitable for callers that assemble runtimes directly. Settings are captured when
 * a runtime is assembled and remain fixed until that runtime is recreated.
 *
 * @property polling Polling behavior
 * @property retry Default retry behavior
 * @property processing Record processing behavior
 * @property instance Instance coordination behavior
 * @property multicaster Spring event multicaster behavior
 * @property processingGroups Opt-in processing group scheduling
 * @property completionBatching Optional batching of processing-state updates and successful record deletions
 *
 * @author Roland Beisel
 * @since 1.10.0
 */
data class OutboxRuntimeSettings(
    val polling: Polling = Polling(),
    val retry: Retry = Retry(),
    val processing: Processing = Processing(),
    val instance: Instance = Instance(),
    val multicaster: Multicaster = Multicaster(),
    val processingGroups: OutboxProcessingGroupSettings = OutboxProcessingGroupSettings(),
    val completionBatching: CompletionBatching = CompletionBatching(),
) {
    /**
     * Immutable batching settings for the single completion worker of one runtime.
     *
     * @property enabled Whether processing-state updates and successful record deletions are batched
     * @property maxBatchSize Maximum number of completions collected per batch
     * @property maxWait Maximum collection time after the first completion arrives
     * @throws IllegalArgumentException if the batch size or batch wait is not positive
     * @throws ArithmeticException if the batch wait in nanoseconds overflows
     * @author Roland Beisel
     * @since 2.0.0
     */
    data class CompletionBatching(
        val enabled: Boolean = false,
        val maxBatchSize: Int = 1024,
        val maxWait: Duration = Duration.ofMillis(1),
    ) {
        init {
            require(maxBatchSize > 0) { "maxBatchSize must be positive" }
            require(maxWait > Duration.ZERO && maxWait.toNanos() > 0) { "maxWait must be positive" }
        }
    }

    /**
     * @property batchSize Maximum number of record keys processed in one batch
     * @property trigger Polling trigger strategy
     * @property dispatchMode How record keys are dispatched within a processing run (since 2.0.0)
     * @property fixed Fixed polling settings
     * @property adaptive Adaptive polling settings
     */
    data class Polling(
        val batchSize: Int = 10,
        val trigger: Trigger = Trigger.FIXED,
        val dispatchMode: DispatchMode = DispatchMode.BATCH,
        val fixed: FixedPolling = FixedPolling(),
        val adaptive: AdaptivePolling = AdaptivePolling(),
    ) {
        /** Available polling trigger strategies. */
        enum class Trigger {
            /** Polls at a constant interval. */
            FIXED,

            /** Adjusts the polling interval based on previous batch utilization. */
            ADAPTIVE,
        }

        /**
         * Available strategies for dispatching record keys within a processing run.
         *
         * @author Aleksander Zamojski
         * @since 2.0.0
         */
        enum class DispatchMode {
            /**
             * Selects up to [Polling.batchSize] record keys per run and waits for all of them
             * before the run ends.
             */
            BATCH,

            /**
             * Keeps up to [Polling.batchSize] record keys in flight and selects new keys while
             * other keys of the run are in progress.
             */
            CONTINUOUS,
        }
    }

    /** @property interval Fixed interval between polling cycles. */
    data class FixedPolling(
        val interval: Duration = Duration.ofSeconds(2),
    )

    /**
     * @property minInterval Minimum interval between polling cycles
     * @property maxInterval Maximum interval between polling cycles
     */
    data class AdaptivePolling(
        val minInterval: Duration = Duration.ofSeconds(1),
        val maxInterval: Duration = Duration.ofSeconds(8),
    )

    /**
     * @property maxRetries Maximum number of retry attempts
     * @property policy Retry policy
     * @property fixed Fixed retry settings
     * @property linear Linear retry settings
     * @property exponential Exponential retry settings
     * @property jitter Maximum jitter added to or subtracted from a retry delay
     * @property includeExceptions Fully qualified names of exceptions to retry
     * @property excludeExceptions Fully qualified names of exceptions that must not be retried
     */
    data class Retry(
        val maxRetries: Int = 3,
        val policy: Policy = Policy.EXPONENTIAL,
        val fixed: FixedRetry = FixedRetry(),
        val linear: LinearRetry = LinearRetry(),
        val exponential: ExponentialRetry = ExponentialRetry(),
        val jitter: Duration = Duration.ZERO,
        val includeExceptions: Set<String> = emptySet(),
        val excludeExceptions: Set<String> = emptySet(),
    ) {
        /** Available retry policies. */
        enum class Policy {
            /** Uses a constant delay between retries. */
            FIXED,

            /** Increases the delay by a constant increment. */
            LINEAR,

            /** Multiplies the delay after each failed attempt. */
            EXPONENTIAL,
        }

        /** @property delay Fixed delay between retries. */
        data class FixedRetry(
            val delay: Duration = Duration.ofSeconds(5),
        )

        /**
         * @property initialDelay Initial delay
         * @property increment Delay added after each attempt
         * @property maxDelay Maximum delay
         */
        data class LinearRetry(
            val initialDelay: Duration = Duration.ofSeconds(2),
            val increment: Duration = Duration.ofSeconds(2),
            val maxDelay: Duration = Duration.ofMinutes(1),
        )

        /**
         * @property initialDelay Initial delay
         * @property multiplier Exponential delay multiplier
         * @property maxDelay Maximum delay
         */
        data class ExponentialRetry(
            val initialDelay: Duration = Duration.ofSeconds(2),
            val multiplier: Double = 2.0,
            val maxDelay: Duration = Duration.ofMinutes(1),
        )
    }

    /**
     * @property stopOnFirstFailure Whether an earlier delayed, retrying or failed record blocks
     * later records with the same processing key
     * @property deleteCompletedRecords Whether successfully processed records are deleted
     * @property executorCorePoolSize Core size of a platform-thread executor
     * @property executorMaxPoolSize Maximum size of a platform-thread executor
     * @property executorConcurrencyLimit Concurrency limit of a virtual-thread executor
     * @property shutdownTimeout Bounds the scheduler's wait for the cancelled run to exit. Active records
     * may still be finishing after this wait. The completion batcher applies the same timeout separately.
     */
    data class Processing(
        val stopOnFirstFailure: Boolean = true,
        val deleteCompletedRecords: Boolean = false,
        val executorCorePoolSize: Int = 4,
        val executorMaxPoolSize: Int = 8,
        val executorConcurrencyLimit: Int = -1,
        val shutdownTimeout: Duration = Duration.ofSeconds(30),
    )

    /**
     * @property heartbeatInterval Interval between instance heartbeats
     * @property staleInstanceTimeout Time after which an instance is considered stale
     * @property gracefulShutdownTimeout Propagation window before removing a stopping instance
     * @property rebalanceInterval Interval between partition rebalancing attempts
     */
    data class Instance(
        val heartbeatInterval: Duration = Duration.ofSeconds(5),
        val staleInstanceTimeout: Duration = Duration.ofSeconds(30),
        val gracefulShutdownTimeout: Duration = Duration.ZERO,
        val rebalanceInterval: Duration = Duration.ofSeconds(10),
    )

    /**
     * @property enabled Whether annotated application events are routed through this runtime
     * @property publishAfterSave Whether saved events are also published to Spring listeners
     */
    data class Multicaster(
        val enabled: Boolean = true,
        val publishAfterSave: Boolean = true,
    )
}

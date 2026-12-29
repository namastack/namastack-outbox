package io.namastack.outbox

import io.namastack.outbox.processing.OutboxProcessingGroupSettings
import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Configuration properties for Outbox functionality.
 *
 * This class defines all configurable aspects of the outbox pattern implementation,
 * including retry policies, processing behavior, and instance management.
 *
 * @param enabled Whether the outbox functionality is enabled. Defaults to true.
 *                Set to false to disable outbox auto-configuration entirely.
 * @param polling Configuration for polling behavior
 * @param retry Configuration for retry mechanisms
 * @param processing Configuration for record processing behavior
 * @param instance Configuration for instance management and coordination
 * @param multicaster Configuration for the custom application event multicaster
 * @param mode Runtime implementation selected during application bootstrap
 * @param processingGroups Opt-in processing group scheduling
 * @param completionBatching Configuration for batching processing-state updates and successful record deletions
 * @param scheduling Configuration for outbox record scheduling
 *
 * @author Roland Beisel
 * @since 0.1.0
 */
@ConfigurationProperties(prefix = "namastack.outbox")
data class OutboxProperties(
    var enabled: Boolean = true,
    var polling: Polling = Polling(),
    var retry: Retry = Retry(),
    var processing: Processing = Processing(),
    var instance: Instance = Instance(),
    var multicaster: Multicaster = Multicaster(),
    var mode: OutboxRuntimeMode = OutboxRuntimeMode.SINGLE,
    var processingGroups: OutboxProcessingGroupSettings = OutboxProcessingGroupSettings(),
    var completionBatching: CompletionBatching = CompletionBatching(),
    var scheduling: Scheduling = Scheduling(),
) {
    /**
     * Configuration for outbox record scheduling.
     *
     * @param batchSize Maximum number of records per scheduling insert batch. Must be positive.
     * @since 2.1.0
     */
    data class Scheduling(
        val batchSize: Int = 256,
    )

    /**
     * Settings for batching processing-state updates and successful record deletions.
     *
     * @param enabled Whether batching is enabled; requires a completion writer
     * @param maxBatchSize Maximum completions collected per batch
     * @param maxWait Maximum collection time after the first completion arrives
     * @author Roland Beisel
     * @since 2.0.0
     */
    data class CompletionBatching(
        var enabled: Boolean = false,
        var maxBatchSize: Int = 1024,
        var maxWait: Duration = Duration.ofMillis(1),
    )

    /**
     * Configuration for polling behavior.
     *
     * @param batchSize Maximum number of record keys to process in a single batch
     * @param trigger The polling trigger strategy to use ("fixed" or "adaptive")
     * @param dispatchMode How record keys are dispatched within a processing run ("batch" or "continuous").
     *        "batch" processes one batch of up to `batch-size` keys per run and waits for all of them
     *        before the run ends. "continuous" keeps up to `batch-size` keys in flight and selects new
     *        keys while other keys of the run are in progress. (since 2.0.0)
     * @param fixed Configuration for fixed polling strategy
     * @param adaptive Configuration for adaptive polling strategy
     */
    data class Polling(
        var batchSize: Int = 10,
        var trigger: String = "fixed",
        var dispatchMode: String = "batch",
        var fixed: FixedPolling = FixedPolling(),
        var adaptive: AdaptivePolling = AdaptivePolling(),
    )

    /**
     * Configuration for fixed polling strategy.
     *
     * @param interval Fixed interval between polling cycles
     */
    data class FixedPolling(
        var interval: Duration = Duration.ofSeconds(2),
    )

    /**
     * Configuration for adaptive polling strategy.
     *
     * Adaptive polling adjusts the polling interval dynamically based on system activity.
     *
     * @param minInterval Minimum interval between polling cycles
     * @param maxInterval Maximum interval between polling cycles
     */
    data class AdaptivePolling(
        var minInterval: Duration = Duration.ofSeconds(1),
        var maxInterval: Duration = Duration.ofSeconds(8),
    )

    /**
     * Configuration for outbox record processing behavior.
     *
     * @param stopOnFirstFailure Whether an earlier delayed, retrying or failed record blocks
     * later records with the same processing key
     * @param deleteCompletedRecords Whether to delete completed records after processing
     * @param executorCorePoolSize Core pool size for the processing executor
     * @param executorMaxPoolSize Maximum pool size for the processing executor
     * @param executorConcurrencyLimit Concurrency limit for the virtual thread executor (-1 for no limit)
     * @param shutdownTimeout Maximum time the scheduler waits for active records and queued tasks to exit.
     * Active records may finish later. Unstarted records stay pending for a subsequent run.
     */
    data class Processing(
        var stopOnFirstFailure: Boolean = true,
        var deleteCompletedRecords: Boolean = false,
        var executorCorePoolSize: Int = 4,
        var executorMaxPoolSize: Int = 8,
        var executorConcurrencyLimit: Int = -1,
        var shutdownTimeout: Duration = Duration.ofSeconds(30),
    )

    /**
     * Configuration for instance management and coordination.
     *
     * @param heartbeatInterval Interval between heartbeats
     * @param staleInstanceTimeout Timeout to consider an instance stale
     * @param gracefulShutdownTimeout Optional propagation window after marking an instance
     *        as shutting down before removing it from the registry. Default: 0 (disabled).
     * @param rebalanceInterval Interval at which partition rebalancing is performed
     */
    data class Instance(
        var heartbeatInterval: Duration = Duration.ofSeconds(5),
        var staleInstanceTimeout: Duration = Duration.ofSeconds(30),
        var gracefulShutdownTimeout: Duration = Duration.ofSeconds(0),
        var rebalanceInterval: Duration = Duration.ofSeconds(10),
    )

    /**
     * Configuration for the custom application event multicaster.
     *
     * Controls the OutboxEventMulticaster bean that intercepts @OutboxEvent annotated events
     * and routes them through the outbox for reliable delivery.
     *
     * @param enabled Whether to enable the custom application event multicaster for @OutboxEvent handling.
     * @param publishAfterSave Whether to publish events to Spring listeners after saving them to the outbox.
     */
    data class Multicaster(
        var enabled: Boolean = true,
        var publishAfterSave: Boolean = true,
    )

    /**
     * Configuration for retry policies and behavior.
     *
     * @param maxRetries Maximum number of retry attempts
     * @param policy Name of the retry policy to use ("fixed", "linear", "exponential")
     * @param fixed Configuration for fixed delay retry
     * @param linear Configuration for linear backoff retry
     * @param exponential Configuration for exponential backoff retry
     * @param jitter Maximum jitter to add or subtract from each delay (0 = no jitter)
     * @param includeExceptions Fully qualified class names of exceptions to retry on
     * @param excludeExceptions Fully qualified class names of exceptions to exclude from retry
     */
    data class Retry(
        var maxRetries: Int = 3,
        var policy: String = "exponential",
        var fixed: FixedRetry = FixedRetry(),
        var linear: LinearRetry = LinearRetry(),
        var exponential: ExponentialRetry = ExponentialRetry(),
        var jitter: Duration = Duration.ofMillis(0),
        var includeExceptions: Set<String> = emptySet(),
        var excludeExceptions: Set<String> = emptySet(),
    ) {
        /**
         * Configuration for fixed delay retry policy.
         *
         * @param delay Fixed delay between retries
         */
        data class FixedRetry(
            var delay: Duration = Duration.ofSeconds(5),
        )

        /**
         * Configuration for linear backoff retry policy.
         *
         * @param initialDelay Initial delay
         * @param increment Amount to add for each subsequent retry
         * @param maxDelay Maximum delay
         */
        data class LinearRetry(
            var initialDelay: Duration = Duration.ofSeconds(2),
            var increment: Duration = Duration.ofSeconds(2),
            var maxDelay: Duration = Duration.ofMinutes(1),
        )

        /**
         * Configuration for exponential backoff retry policy.
         *
         * @param initialDelay Initial delay
         * @param multiplier Multiplier for exponential backoff
         * @param maxDelay Maximum delay
         */
        data class ExponentialRetry(
            var initialDelay: Duration = Duration.ofSeconds(2),
            var multiplier: Double = 2.0,
            var maxDelay: Duration = Duration.ofMinutes(1),
        )
    }
}

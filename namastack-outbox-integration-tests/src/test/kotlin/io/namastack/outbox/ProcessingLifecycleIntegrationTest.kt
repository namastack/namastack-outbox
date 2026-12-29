package io.namastack.outbox

import io.namastack.outbox.annotation.OutboxFallbackHandler
import io.namastack.outbox.annotation.OutboxHandler
import io.namastack.outbox.config.JdbcOutboxAutoConfiguration
import io.namastack.outbox.config.JdbcOutboxCompletionAutoConfiguration
import io.namastack.outbox.config.JdbcOutboxSchemaAutoConfiguration
import io.namastack.outbox.config.OutboxCompletionAutoConfiguration
import io.namastack.outbox.config.OutboxCoreInfrastructureAutoConfiguration
import io.namastack.outbox.config.OutboxCoreProcessingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreSchedulingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreThreadingAutoConfiguration
import io.namastack.outbox.handler.OutboxFailureContext
import io.namastack.outbox.partition.PartitionCoordinator
import io.namastack.outbox.partition.PartitionHasher
import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.h2.jdbcx.JdbcDataSource
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.springframework.beans.factory.getBean
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.locks.ReentrantLock
import javax.sql.DataSource

class ProcessingLifecycleIntegrationTest {
    private val dataSource =
        JdbcDataSource().apply {
            setURL("jdbc:h2:mem:lifecycle-${UUID.randomUUID()}")
            user = "sa"
        }

    private val runner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    TaskExecutionAutoConfiguration::class.java,
                    TaskSchedulingAutoConfiguration::class.java,
                    OutboxCoreInfrastructureAutoConfiguration::class.java,
                    OutboxCoreThreadingAutoConfiguration::class.java,
                    OutboxCoreProcessingAutoConfiguration::class.java,
                    OutboxCoreSchedulingAutoConfiguration::class.java,
                    OutboxCompletionAutoConfiguration::class.java,
                    JdbcOutboxAutoConfiguration::class.java,
                    JdbcOutboxSchemaAutoConfiguration::class.java,
                    JdbcOutboxCompletionAutoConfiguration::class.java,
                    OutboxJacksonAutoConfiguration::class.java,
                ),
            ).withBean(DataSource::class.java, { dataSource })
            .withBean(JdbcTransactionManager::class.java, { JdbcTransactionManager(dataSource) })
            .withBean(BlockingHandler::class.java)
            .withPropertyValues(
                "namastack.outbox.polling.fixed.interval=50ms",
                "namastack.outbox.instance.rebalance-interval=200ms",
            )

    enum class StopMode { STOP, PAUSE, CLOSE }

    @ParameterizedTest(name = "{0}, virtual threads = {1}, {2}, batched completions = {3}")
    @MethodSource("configurations")
    fun `shutdown finishes A1 and preserves A2 and the waiting key for the next run`(
        mode: String,
        virtualThreads: Boolean,
        stopMode: StopMode,
        batchedCompletions: Boolean,
    ) {
        val configured =
            runner.withPropertyValues(
                "spring.threads.virtual.enabled=$virtualThreads",
                "namastack.outbox.polling.dispatch-mode=$mode",
                "namastack.outbox.processing.executor-core-pool-size=1",
                "namastack.outbox.processing.executor-max-pool-size=1",
                "namastack.outbox.processing.executor-concurrency-limit=1",
                "namastack.outbox.completion-batching.enabled=$batchedCompletions",
            )

        // Keep the database alive across context close and takeover.
        dataSource.connection.use {
            configured.run { context ->
                val application = context.sourceApplicationContext
                val processing = context.getBean<OutboxProcessingScheduler>()
                val records = context.getBean<OutboxRecordRepository>()
                val handler = context.getBean<BlockingHandler>()
                val backlog = createBacklog()
                records.createAll(backlog)
                var stopped: CompletableFuture<Void>? = null
                try {
                    assertThat(handler.started.await(5, SECONDS)).isTrue()
                    if (virtualThreads) {
                        context.awaitWaitingRebalance()
                    } else {
                        val executor = context.getBean<ThreadPoolTaskExecutor>("outboxTaskExecutor")
                        await().atMost(5, SECONDS).until { executor.queueSize == 1 }
                    }

                    stopped =
                        CompletableFuture.runAsync {
                            when (stopMode) {
                                StopMode.STOP -> processing.stop()
                                StopMode.PAUSE -> application.pause()
                                StopMode.CLOSE -> application.close()
                            }
                        }
                    await().atMost(5, SECONDS).until { !processing.isRunning }
                    assertThat(stopped).isNotDone()
                } finally {
                    handler.release.countDown()
                    stopped?.get(5, SECONDS)
                }

                assertThat(handler.calls).containsExactly("A1")
                assertThat(records.findCompletedRecords().single().id).isEqualTo(backlog.first().id)
                val pending = records.findPendingRecords().associateBy { it.id }
                assertThat(pending).hasSize(3)
                for (original in backlog.drop(1)) {
                    val remaining = pending.getValue(original.id)
                    assertThat(remaining.status).isEqualTo(original.status)
                    assertThat(remaining.failureCount).isEqualTo(original.failureCount)
                    assertThat(remaining.nextRetryAt).isEqualTo(original.nextRetryAt)
                }

                if (stopMode == StopMode.CLOSE) {
                    configured.run { replacement ->
                        val successor = replacement.getBean<BlockingHandler>()
                        successor.release.countDown()
                        assertResumed(replacement.getBean<OutboxRecordRepository>(), successor, listOf("A2"))
                    }
                } else {
                    if (stopMode == StopMode.PAUSE) application.restart() else processing.start()
                    assertResumed(records, handler, listOf("A1", "A2"))
                }
            }
        }
    }

    /** Give the two keys deterministic ordering independent of UUID generation and database precision. */
    private fun createBacklog(): List<OutboxRecord<String>> =
        listOf("A1", "A2", "B1", "B2").mapIndexed { index, payload ->
            val createdAt = Instant.parse("2025-01-01T00:00:00Z").plusSeconds(index.toLong())
            OutboxRecord
                .Builder<String>()
                .key(payload.take(1))
                .payload(payload)
                .handlerId("blocking")
                .build(Clock.fixed(createdAt, ZoneOffset.UTC))
        }

    /** Compare each key separately because delivery order across keys is unspecified. */
    private fun assertResumed(
        records: OutboxRecordRepository,
        handler: BlockingHandler,
        expectedA: List<String>,
    ) {
        await().atMost(5, SECONDS).untilAsserted {
            assertThat(records.findCompletedRecords()).hasSize(4)
        }
        assertThat(handler.calls.filter { it.startsWith("A") }).containsExactlyElementsOf(expectedA)
        assertThat(handler.calls.filter { it.startsWith("B") }).containsExactly("B1", "B2")
    }

    @Test
    fun `two active records persist retry and fallback outcomes after shutdown starts`() {
        dataSource.connection.use {
            runner
                .withPropertyValues(
                    "namastack.outbox.retry.policy=fixed",
                    "namastack.outbox.retry.fixed.delay=1m",
                    "namastack.outbox.retry.exclude-exceptions=java.lang.IllegalArgumentException",
                    "namastack.outbox.completion-batching.enabled=true",
                ).run { context ->
                    val processing = context.getBean<OutboxProcessingScheduler>()
                    val handler = context.getBean<BlockingHandler>()
                    val records = context.getBean<OutboxRecordRepository>()
                    context.getBean<TransactionTemplate>("outboxTransactionTemplate").executeWithoutResult {
                        val outbox = context.getBean<Outbox>()
                        outbox.schedule("retry", "A")
                        outbox.schedule("fallback", "B")
                    }

                    var stopped: CompletableFuture<Void>? = null
                    try {
                        await().atMost(5, SECONDS).until { handler.calls.size == 2 }
                        stopped = CompletableFuture.runAsync { processing.stop() }
                        await().atMost(5, SECONDS).until { !processing.isRunning }
                    } finally {
                        handler.release.countDown()
                        stopped?.get(5, SECONDS)
                    }

                    val retry = records.findPendingRecords().single()
                    assertThat(retry.payload).isEqualTo("retry")
                    assertThat(retry.failureCount).isOne()
                    assertThat(retry.nextRetryAt).isAfter(retry.createdAt)
                    assertThat(records.findCompletedRecords().single().payload).isEqualTo("fallback")
                    assertThat(handler.fallbacks).containsExactly("fallback")
                }
        }
    }

    @Test
    fun `platform scheduler keeps partitions registered while draining after the processing timeout`() {
        dataSource.connection.use {
            runner.withPropertyValues("namastack.outbox.processing.shutdown-timeout=100ms").run { original ->
                val scheduler = original.getBean<ThreadPoolTaskScheduler>(OutboxProcessingScheduler.SCHEDULER_NAME)
                val handler = original.getBean<BlockingHandler>()
                val application = original.sourceApplicationContext
                original.schedule("A1")
                assertThat(handler.started.await(5, SECONDS)).isTrue()

                val closing = CompletableFuture.runAsync { application.close() }
                try {
                    // The processing timeout has expired once Spring stops the underlying scheduler.
                    await().atMost(5, SECONDS).until { !scheduler.isRunning }
                    runner.run { replacement ->
                        val coordinator = replacement.getBean<PartitionCoordinator>()
                        val partition = PartitionHasher.getPartitionForRecordKey("A")
                        val second = replacement.getBean<BlockingHandler>()
                        second.release.countDown()
                        assertThat(coordinator.getAssignedPartitionNumbers()).doesNotContain(partition)

                        handler.release.countDown()
                        closing.get(5, SECONDS)
                        coordinator.rebalance()
                        assertThat(coordinator.getAssignedPartitionNumbers()).contains(partition)
                        replacement.schedule("A2")
                        await().atMost(5, SECONDS).untilAsserted {
                            assertThat(replacement.getBean<OutboxRecordRepository>().findCompletedRecords()).hasSize(2)
                        }
                        assertThat(second.calls).containsExactly("A2")
                    }
                } finally {
                    handler.release.countDown()
                    closing.get(5, SECONDS)
                }
            }
        }
    }

    // On virtual threads, Spring waits for fixed-delay tasks. Make sure the rebalance is already
    // waiting for the active run's assignment lock before closing or pausing the context.
    private fun ApplicationContext.awaitWaitingRebalance() {
        val coordinator = getBean<PartitionCoordinator>()
        val lock = ReflectionTestUtils.getField(coordinator, "assignmentLock") as ReentrantLock
        await().atMost(5, SECONDS).until { lock.hasQueuedThreads() }
    }

    private fun ApplicationContext.schedule(payload: String) {
        getBean<TransactionTemplate>("outboxTransactionTemplate").executeWithoutResult {
            getBean<Outbox>().schedule(payload, "A")
        }
    }

    class BlockingHandler {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = CopyOnWriteArrayList<String>()
        val fallbacks = CopyOnWriteArrayList<String>()

        @OutboxHandler(id = "blocking")
        fun handle(payload: String) {
            calls.add(payload)
            started.countDown()
            check(release.await(20, SECONDS))
            when (payload) {
                "retry" -> throw IllegalStateException("temporary failure")
                "fallback" -> throw IllegalArgumentException("non-retryable failure")
            }
        }

        @OutboxFallbackHandler
        fun handleFailure(
            payload: String,
            context: OutboxFailureContext,
        ) {
            check(context.nonRetryableException)
            fallbacks.add(payload)
        }
    }

    companion object {
        @JvmStatic
        fun configurations() =
            buildList {
                for (mode in listOf("batch", "continuous")) {
                    for (stopMode in StopMode.entries) {
                        for (batchedCompletions in listOf(false, true)) {
                            add(Arguments.of(mode, false, stopMode, batchedCompletions))
                            if (Runtime.version().feature() >= 21) {
                                add(Arguments.of(mode, true, stopMode, batchedCompletions))
                            }
                        }
                    }
                }
            }
    }
}

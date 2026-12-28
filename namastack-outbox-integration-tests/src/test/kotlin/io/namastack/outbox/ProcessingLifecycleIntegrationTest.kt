package io.namastack.outbox

import io.namastack.outbox.annotation.OutboxHandler
import io.namastack.outbox.config.JdbcOutboxAutoConfiguration
import io.namastack.outbox.config.JdbcOutboxCompletionAutoConfiguration
import io.namastack.outbox.config.JdbcOutboxSchemaAutoConfiguration
import io.namastack.outbox.config.OutboxCompletionAutoConfiguration
import io.namastack.outbox.config.OutboxCoreInfrastructureAutoConfiguration
import io.namastack.outbox.config.OutboxCoreProcessingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreSchedulingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreThreadingAutoConfiguration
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
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionTemplate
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

    @ParameterizedTest(name = "{0}, virtual threads = {1}, pause = {2}, batched completions = {3}")
    @MethodSource("configurations")
    fun `signals shutdown while a handler is blocked and persists its completion`(
        mode: String,
        virtualThreads: Boolean,
        pause: Boolean,
        batchedCompletions: Boolean,
    ) {
        // Keep H2 alive so completion can be checked after the context has closed.
        dataSource.connection.use {
            runner
                .withPropertyValues(
                    "spring.threads.virtual.enabled=$virtualThreads",
                    "namastack.outbox.polling.dispatch-mode=$mode",
                    "namastack.outbox.completion-batching.enabled=$batchedCompletions",
                ).run { context ->
                    val application = context.sourceApplicationContext
                    val processing = context.getBean<OutboxProcessingScheduler>()
                    val records = context.getBean<OutboxRecordRepository>()
                    val handler = context.getBean<BlockingHandler>()
                    var stopped: CompletableFuture<Void>? = null
                    context.schedule("A1")
                    try {
                        assertThat(handler.started.await(5, SECONDS)).isTrue()
                        if (virtualThreads) context.awaitWaitingRebalance()

                        stopped =
                            CompletableFuture.runAsync {
                                if (pause) application.pause() else application.close()
                            }
                        await().atMost(5, SECONDS).until { !processing.isRunning }
                        assertThat(stopped).isNotDone()
                    } finally {
                        handler.release.countDown()
                        stopped?.get(5, SECONDS)
                    }

                    assertThat(records.findCompletedRecords()).hasSize(1)
                    if (pause) {
                        application.restart()
                        context.schedule("A2")
                        await().atMost(5, SECONDS).untilAsserted {
                            assertThat(records.findCompletedRecords()).hasSize(2)
                        }
                        assertThat(handler.calls).containsExactly("A1", "A2")
                    }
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

        @OutboxHandler
        fun handle(payload: String) {
            calls.add(payload)
            started.countDown()
            check(release.await(20, SECONDS))
        }
    }

    companion object {
        @JvmStatic
        fun configurations() =
            buildList {
                for (mode in listOf("batch", "continuous")) {
                    for (pause in listOf(false, true)) {
                        for (batchedCompletions in listOf(false, true)) {
                            add(Arguments.of(mode, false, pause, batchedCompletions))
                            if (Runtime.version().feature() >= 21) {
                                add(Arguments.of(mode, true, pause, batchedCompletions))
                            }
                        }
                    }
                }
            }
    }
}

package io.namastack.outbox

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.namastack.outbox.completion.OutboxCompletion
import io.namastack.outbox.completion.OutboxCompletionPersistence
import io.namastack.outbox.completion.OutboxCompletionWriter
import io.namastack.outbox.completion.OutboxRecordCompleter
import io.namastack.outbox.config.OutboxCompletionAutoConfiguration
import io.namastack.outbox.config.OutboxCoreInfrastructureAutoConfiguration
import io.namastack.outbox.config.OutboxCoreMulticasterAutoConfiguration
import io.namastack.outbox.config.OutboxCoreProcessingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreSchedulingAutoConfiguration
import io.namastack.outbox.config.OutboxCoreThreadingAutoConfiguration
import io.namastack.outbox.config.OutboxRuntimeModeAutoConfiguration
import io.namastack.outbox.context.OutboxContextCollector
import io.namastack.outbox.context.OutboxContextProvider
import io.namastack.outbox.dispatch.BatchKeyDispatcher
import io.namastack.outbox.dispatch.ContinuousKeyDispatcher
import io.namastack.outbox.dispatch.OutboxKeyDispatcher
import io.namastack.outbox.handler.OutboxHandlerIdentity
import io.namastack.outbox.handler.OutboxHandlerInfrastructureFactory
import io.namastack.outbox.handler.OutboxRecordMetadata
import io.namastack.outbox.handler.OutboxTypedHandler
import io.namastack.outbox.handler.invoker.OutboxHandlerInvoker
import io.namastack.outbox.instance.OutboxInstance
import io.namastack.outbox.instance.OutboxInstanceRegistry
import io.namastack.outbox.instance.OutboxInstanceRepository
import io.namastack.outbox.instrumentation.OutboxHandlerInvocation
import io.namastack.outbox.instrumentation.OutboxInstrumentation
import io.namastack.outbox.instrumentation.OutboxRecordProcessingInvocation
import io.namastack.outbox.instrumentation.OutboxRecordProcessingOutcome
import io.namastack.outbox.instrumentation.OutboxScheduleInvocation
import io.namastack.outbox.partition.PartitionAssignmentRepository
import io.namastack.outbox.partition.PartitionCoordinator
import io.namastack.outbox.processor.OutboxRecordProcessorChainInvoker
import io.namastack.outbox.retry.OutboxRetryPolicy
import io.namastack.outbox.trigger.AdaptivePollingTrigger
import io.namastack.outbox.trigger.FixedPollingTrigger
import io.namastack.outbox.trigger.OutboxPollingTrigger
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledForJreRange
import org.junit.jupiter.api.condition.JRE
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.getBean
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration
import org.springframework.boot.autoconfigure.task.TaskSchedulingAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.Ordered
import org.springframework.core.task.SimpleAsyncTaskExecutor
import org.springframework.core.task.TaskExecutor
import org.springframework.scheduling.TaskScheduler
import org.springframework.scheduling.TriggerContext
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@DisplayName("OutboxCoreAutoConfiguration")
class OutboxCoreAutoConfigurationTest {
    private val contextRunner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    TaskExecutionAutoConfiguration::class.java,
                    TaskSchedulingAutoConfiguration::class.java,
                    OutboxRuntimeModeAutoConfiguration::class.java,
                    OutboxCoreInfrastructureAutoConfiguration::class.java,
                    OutboxCoreThreadingAutoConfiguration::class.java,
                    OutboxCoreProcessingAutoConfiguration::class.java,
                    OutboxCoreSchedulingAutoConfiguration::class.java,
                    OutboxCoreMulticasterAutoConfiguration::class.java,
                ),
            )

    @Test
    fun `uses a custom completion persistence bean`() {
        val completionPersistence = mockk<OutboxCompletionPersistence>(relaxed = true)
        contextRunner
            .withUserConfiguration(MinimalTestConfig::class.java)
            .withBean(OutboxCompletionPersistence::class.java, { completionPersistence })
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean<OutboxCompletionPersistence>()).isSameAs(completionPersistence)

                val record =
                    OutboxRecord
                        .Builder<String>()
                        .key("order-1")
                        .payload("event")
                        .handlerId("handler")
                        .build(context.getBean<Clock>())
                context.getBean<OutboxRecordCompleter>().complete(record)

                verify(exactly = 1) { completionPersistence.updateProcessingState(record) }
                verify(exactly = 0) { context.getBean<OutboxRecordRepository>().updateProcessingState(record) }
            }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 3])
    fun `retry and permanent failure use the configured batch writer`(maxRetries: Int) {
        val handlerInvoker = mockk<OutboxHandlerInvoker>(relaxed = true)
        every { handlerInvoker.dispatch(any()) } throws IllegalStateException("Handler failed")
        val writer = mockk<OutboxCompletionWriter>()
        every { writer.writeUpdates(any()) } answers {
            firstArg<List<OutboxCompletion.Update>>().map { Result.success(Unit) }
        }
        contextRunner
            .withConfiguration(AutoConfigurations.of(OutboxCompletionAutoConfiguration::class.java))
            .withUserConfiguration(MinimalTestConfig::class.java)
            .withBean(OutboxHandlerInvoker::class.java, { handlerInvoker })
            .withBean(OutboxCompletionWriter::class.java, { writer })
            .withPropertyValues(
                "namastack.outbox.completion-batching.enabled=true",
                "namastack.outbox.processing.delete-completed-records=true",
                "namastack.outbox.retry.max-retries=$maxRetries",
            ).run { context ->
                assertThat(context).hasNotFailed()
                val record = OutboxRecordTestFactory.outboxRecord(completedAt = null, failureCount = 1)

                val outcome = context.getBean<OutboxRecordProcessorChainInvoker>().process(record)

                val expectedStatus = if (maxRetries == 1) OutboxRecordStatus.FAILED else OutboxRecordStatus.NEW
                val expectedOutcome =
                    if (maxRetries == 1) {
                        OutboxRecordProcessingOutcome.FAILED
                    } else {
                        OutboxRecordProcessingOutcome.RETRY_SCHEDULED
                    }
                assertThat(outcome).isEqualTo(expectedOutcome)
                verify(exactly = 1) {
                    writer.writeUpdates(
                        match {
                            it.single().recordId == record.id &&
                                it.single().status == expectedStatus &&
                                it.single().failureCount == 2 &&
                                it.single().failureReason == "Handler failed" &&
                                it.single().nextRetryAt == record.nextRetryAt &&
                                it.single().completedAt == null
                        },
                    )
                }
                verify(exactly = 0) { writer.writeDeletions(any()) }
                verify(
                    exactly = 0,
                ) { context.getBean<OutboxRecordRepository>().updateProcessingState(any<OutboxRecord<Any>>()) }
            }
    }

    @Test
    fun `supports cycle batch sizes larger than the portable record fetch limit`() {
        contextRunner
            .withUserConfiguration(ConfigWithProcessingGroupHandler::class.java)
            .withPropertyValues("namastack.outbox.polling.batch-size=2500")
            .run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context.getBean<OutboxProperties>().polling.batchSize).isEqualTo(2500)
                val scheduler = context.getBean<OutboxProcessingScheduler>()
                val settings =
                    ReflectionTestUtils.getField(
                        scheduler,
                        "settings",
                    ) as io.namastack.outbox.runtime.OutboxRuntimeSettings
                assertThat(settings.polling.batchSize).isEqualTo(2500)
            }
    }

    @Nested
    @DisplayName("Processing Groups")
    inner class ProcessingGroups {
        @BeforeEach
        fun setUpTransactionState() {
            TransactionSynchronizationManager.setActualTransactionActive(true)
        }

        @AfterEach
        fun clearTransactionState() {
            TransactionSynchronizationManager.clear()
        }

        @Test
        fun `leaves processing group writes disabled by default`() {
            contextRunner
                .withUserConfiguration(ConfigWithProcessingGroupHandler::class.java)
                .run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context.getBean<OutboxProperties>().processingGroups.enabled).isFalse()

                    context.getBean<Outbox>().schedule("event", "order-42")

                    verify(exactly = 1) {
                        context
                            .getBean<OutboxRecordRepository>()
                            .create(match<OutboxRecord<Any>> { it.key == "order-42" })
                    }
                }
        }

        @Test
        fun `binds opt-in into the single-mode producer`() {
            contextRunner
                .withUserConfiguration(ConfigWithProcessingGroupHandler::class.java)
                .withPropertyValues(
                    "namastack.outbox.processing-groups.enabled=true",
                ).run { context ->
                    assertThat(context).hasNotFailed()
                    val settings = context.getBean<OutboxProperties>().processingGroups
                    assertThat(settings.enabled).isTrue()

                    context.getBean<Outbox>().schedule("event", "order-42")

                    verify(exactly = 1) {
                        context
                            .getBean<OutboxRecordRepository>()
                            .create(match<OutboxRecord<Any>> { it.key == "~ns.pg1~billing:order-42" })
                    }
                }
        }
    }

    @Nested
    @DisplayName("Core Beans")
    inner class CoreBeans {
        @Test
        fun `creates default clock when none provided`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(Clock::class.java)
                }
        }

        @Test
        fun `uses custom clock when provided`() {
            val expectedInstant = Instant.parse("2020-02-02T00:00:00Z")
            val expectedZone = ZoneId.systemDefault()

            contextRunner
                .withUserConfiguration(ConfigWithCustomClock::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(Clock::class.java)

                    val clock = context.getBean("clock") as Clock
                    assertThat(clock.instant()).isEqualTo(expectedInstant)
                    assertThat(clock.zone).isEqualTo(expectedZone)
                }
        }

        @Test
        fun `creates default instance registry`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxInstanceRegistry::class.java)
                    val instanceRegistry = context.getBean<OutboxInstanceRegistry>()

                    // verify injected scheduler is the same as outboxHeartbeatScheduler
                    val injectedScheduler =
                        ReflectionTestUtils.getField(instanceRegistry, "taskScheduler") as TaskScheduler
                    val heartbeatScheduler = context.getBean("outboxHeartbeatScheduler") as TaskScheduler
                    assertThat(injectedScheduler).isSameAs(heartbeatScheduler)
                }
        }

        @Test
        fun `creates default processing scheduler`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxProcessingScheduler::class.java)
                    val processingScheduler = context.getBean<OutboxProcessingScheduler>()

                    // verify injected scheduler is the same as outboxDefaultScheduler
                    val injectedScheduler =
                        ReflectionTestUtils.getField(processingScheduler, "taskScheduler") as TaskScheduler
                    val heartbeatScheduler = context.getBean("outboxDefaultScheduler") as TaskScheduler
                    assertThat(injectedScheduler).isSameAs(heartbeatScheduler)

                    // verify injected Executor is the same as outboxTaskExecutor
                    val keyDispatcher = ReflectionTestUtils.getField(processingScheduler, "keyDispatcher")
                    val injectedExecutor =
                        ReflectionTestUtils.getField(keyDispatcher!!, "taskExecutor") as TaskExecutor
                    val outboxTaskExecutor = context.getBean("outboxTaskExecutor") as TaskExecutor
                    assertThat(injectedExecutor).isSameAs(outboxTaskExecutor)
                }
        }

        @Test
        fun `does not create channel handler infrastructure factory in single mode`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).doesNotHaveBean(OutboxHandlerInfrastructureFactory::class.java)
                }
        }

        @Test
        fun `starts lifecycle components in dependency order`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context.getBean<OutboxInstanceRegistry>().phase).isEqualTo(0)
                    assertThat(context.getBean<PartitionCoordinator>().phase).isEqualTo(1)
                    assertThat(context.getBean<OutboxProcessingScheduler>().phase).isEqualTo(3)
                }
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `context close stops processing before the polling scheduler waits for its task`(virtualThreads: Boolean) {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues("spring.threads.virtual.enabled=$virtualThreads")
                .run { context ->
                    val scheduler = context.getBean("outboxDefaultScheduler") as TaskScheduler
                    val processingScheduler = context.getBean<OutboxProcessingScheduler>()
                    val started = CountDownLatch(1)
                    val finished = CountDownLatch(1)
                    var stoppedWhileTaskRan = false

                    scheduler.schedule(
                        {
                            started.countDown()
                            val deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos()
                            while (processingScheduler.isRunning && System.nanoTime() < deadline) {
                                Thread.sleep(10)
                            }
                            stoppedWhileTaskRan = !processingScheduler.isRunning
                            finished.countDown()
                        },
                        Instant.now(),
                    )
                    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue()

                    context.sourceApplicationContext.close()

                    assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue()
                    assertThat(stoppedWhileTaskRan).isTrue()
                }
        }

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `polling scheduler accepts work again after pause and restart`(virtualThreads: Boolean) {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues("spring.threads.virtual.enabled=$virtualThreads")
                .run { context ->
                    context.sourceApplicationContext.pause()
                    context.sourceApplicationContext.restart()

                    val ran = CountDownLatch(1)
                    val scheduler = context.getBean("outboxDefaultScheduler") as TaskScheduler
                    scheduler.schedule({ ran.countDown() }, Instant.now())

                    assertThat(ran.await(2, TimeUnit.SECONDS)).isTrue()
                    assertThat(context.getBean<OutboxProcessingScheduler>().isRunning).isTrue()
                }
        }
    }

    @Nested
    @DisplayName("Instrumentation")
    inner class InstrumentationConfiguration {
        @BeforeEach
        fun setUpTransactionState() {
            TransactionSynchronizationManager.setActualTransactionActive(true)
        }

        @AfterEach
        fun clearTransactionState() {
            TransactionSynchronizationManager.clear()
        }

        @Test
        fun `uses no-op instrumentation and default channel without instrumentation beans`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxChannelNameProvider::class.java)
                    assertThat(context.getBean<OutboxChannelNameProvider>().getChannelName()).isEqualTo("default")

                    val outbox = context.getBean<Outbox>() as OutboxService
                    assertThat(context.getBeansOfType(OutboxInstrumentation::class.java)).isEmpty()
                    outbox.schedule("payload", "record-key")
                }
        }

        @Test
        fun `composes ordered instrumentation beans for core operations`() {
            ConfigWithOrderedInstrumentations.events.clear()

            contextRunner
                .withUserConfiguration(ConfigWithOrderedInstrumentations::class.java)
                .run { context ->

                    val outbox = context.getBean<Outbox>() as OutboxService
                    outbox.schedule("payload", "record-key")

                    val record = OutboxRecordTestFactory.outboxRecord(handlerId = "ordered-handler")
                    context.getBean<OutboxRecordProcessorChainInvoker>().process(record)

                    assertThat(ConfigWithOrderedInstrumentations.events)
                        .containsExactly(
                            "outer.schedule.before",
                            "inner.schedule.before",
                            "inner.schedule.after",
                            "outer.schedule.after",
                            "outer.record.before",
                            "inner.record.before",
                            "outer.handler.before",
                            "inner.handler.before",
                            "handler.action",
                            "inner.handler.after",
                            "outer.handler.after",
                            "inner.record.after",
                            "outer.record.after",
                        )
                    assertThat(context.getBeansOfType(OutboxInstrumentation::class.java)).hasSize(2)
                }
        }

        @Test
        fun `uses a custom channel name provider bean`() {
            contextRunner
                .withUserConfiguration(ConfigWithCustomChannelNameProvider::class.java)
                .run { context ->
                    val provider = context.getBean<OutboxChannelNameProvider>()

                    assertThat(provider).isSameAs(ConfigWithCustomChannelNameProvider.provider)
                }
        }

        @Test
        fun `instrumentation bean may depend on Outbox without a startup cycle`() {
            contextRunner
                .withUserConfiguration(ConfigWithOutboxDependentInstrumentation::class.java)
                .run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context).hasSingleBean(OutboxInstrumentation::class.java)
                    context.getBean<Outbox>().schedule("payload", "record-key")
                }
        }

        @Test
        fun `channel name provider may depend on Outbox without a startup cycle`() {
            contextRunner
                .withUserConfiguration(ConfigWithOutboxDependentChannelNameProvider::class.java)
                .run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context.getBean<OutboxChannelNameProvider>().getChannelName()).isEqualTo("orders")
                    context.getBean<Outbox>().schedule("payload", "record-key")
                }
        }

        @Test
        fun `context provider may depend on Outbox without a startup cycle`() {
            contextRunner
                .withUserConfiguration(ConfigWithOutboxDependentContextProvider::class.java)
                .run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context.getBean<OutboxContextCollector>().collectContext())
                        .containsEntry("source", "outbox")
                }
        }
    }

    @Nested
    @DisplayName("Retry Policy")
    inner class RetryPolicyConfiguration {
        @Test
        fun `creates exponential backoff policy by default`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxRetryPolicy::class.java)
                    val policy = context.getBean<OutboxRetryPolicy>()

                    // failureCount: 1 -> 2s, 2 -> 4s, 3 -> 8s, 4 -> 16s, 5 -> 32s, 6 -> 60s (cap)
                    assertThat(policy.nextDelay(1)).isEqualTo(Duration.ofSeconds(2))
                    assertThat(policy.nextDelay(2)).isEqualTo(Duration.ofSeconds(4))
                    assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(8))
                    assertThat(policy.nextDelay(4)).isEqualTo(Duration.ofSeconds(16))
                    assertThat(policy.nextDelay(5)).isEqualTo(Duration.ofSeconds(32))
                    assertThat(policy.nextDelay(6)).isEqualTo(Duration.ofSeconds(60))
                }
        }

        @Test
        fun `creates fixed retry policy when configured`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.retry.policy=fixed",
                    "namastack.outbox.retry.fixed.delay=2000",
                ).run { context ->
                    assertThat(context).hasSingleBean(OutboxRetryPolicy::class.java)
                    val policy = context.getBean<OutboxRetryPolicy>()

                    // failureCount: 1 -> 2s, 2 -> 2s, 3 -> 2s
                    assertThat(policy.nextDelay(1)).isEqualTo(Duration.ofSeconds(2))
                    assertThat(policy.nextDelay(2)).isEqualTo(Duration.ofSeconds(2))
                    assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(2))
                }
        }

        @Test
        fun `uses custom default retry policy when provided`() {
            contextRunner
                .withUserConfiguration(ConfigWithCustomRetryPolicy::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxRetryPolicy::class.java)
                    val policy = context.getBean<OutboxRetryPolicy>()

                    // failureCount: 1 -> 1s, 2 -> 1s, 3 -> 1s
                    assertThat(policy.nextDelay(1)).isEqualTo(Duration.ofSeconds(1))
                    assertThat(policy.nextDelay(2)).isEqualTo(Duration.ofSeconds(1))
                    assertThat(policy.nextDelay(3)).isEqualTo(Duration.ofSeconds(1))
                }
        }
    }

    @Nested
    @DisplayName("Required Dependencies")
    inner class RequiredDependencies {
        @Nested
        @DisplayName("OutboxRecordRepository")
        inner class RepositoryDependency {
            @Test
            fun `creates scheduler when repository exists`() {
                contextRunner
                    .withUserConfiguration(MinimalTestConfig::class.java)
                    .run { context ->
                        assertThat(context).hasSingleBean(OutboxRecordRepository::class.java)
                        assertThat(context).hasSingleBean(OutboxProcessingScheduler::class.java)
                    }
            }

            @Test
            fun `fails when repository is missing`() {
                contextRunner
                    .withUserConfiguration(ConfigWithoutRepository::class.java)
                    .run { context ->
                        assertThat(context).hasFailed()
                        assertThat(context.startupFailure)
                            .hasMessageContaining("OutboxRecordRepository")
                    }
            }
        }
    }

    @Nested
    @DisplayName("Configuration Properties")
    inner class PropertyConfiguration {
        @Test
        fun `applies instance configuration properties`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.instance.stale-instance-timeout=1m",
                    "namastack.outbox.instance.heartbeat-interval=1h",
                    "namastack.outbox.instance.graceful-shutdown-timeout=500ms",
                ).run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context).hasSingleBean(OutboxInstanceRegistry::class.java)
                    val properties = context.getBean<OutboxProperties>()
                    assertThat(properties.instance.staleInstanceTimeout.seconds).isEqualTo(60)
                    assertThat(properties.instance.heartbeatInterval.toMinutes()).isEqualTo(60)
                    assertThat(properties.instance.gracefulShutdownTimeout.toMillis()).isEqualTo(500)
                }
        }

        @Test
        fun `applies shutdown timeout configuration property`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.processing.shutdown-timeout=500ms",
                ).run { context ->
                    assertThat(context).hasNotFailed()
                    assertThat(context).hasSingleBean(OutboxInstanceRegistry::class.java)
                    val properties = context.getBean<OutboxProperties>()
                    assertThat(properties.processing.shutdownTimeout.toMillis()).isEqualTo(500)
                }
        }
    }

    @Nested
    @DisplayName("TaskExecutor Configuration")
    inner class TaskExecutorConfiguration {
        @Test
        fun `outboxTaskExecutor accepts work again before processing components restart`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    val executor = context.getBean<ThreadPoolTaskExecutor>("outboxTaskExecutor")
                    val coordinator = context.getBean<PartitionCoordinator>()
                    val probe = ExecutorProbe(executor, phase = coordinator.phase)
                    context.sourceApplicationContext.beanFactory.registerSingleton("executorProbe", probe)

                    context.sourceApplicationContext.pause()
                    context.sourceApplicationContext.restart()

                    assertThat(probe.ranOnStart).isTrue()
                }
        }

        @Test
        fun `creates default outboxTaskExecutor with default pool sizes`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    val executor = context.getBean("outboxTaskExecutor")

                    assertThat(executor)
                        .isInstanceOfSatisfying(ThreadPoolTaskExecutor::class.java) {
                            assertThat(it.corePoolSize).isEqualTo(4)
                            assertThat(it.maxPoolSize).isEqualTo(8)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-proc-")
                        }
                }
        }

        @Test
        fun `applies custom pool sizes from properties`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.processing.executor-core-pool-size=7",
                    "namastack.outbox.processing.executor-max-pool-size=15",
                ).run { context ->
                    val executor = context.getBean("outboxTaskExecutor")

                    assertThat(executor)
                        .isInstanceOfSatisfying(ThreadPoolTaskExecutor::class.java) {
                            assertThat(it.corePoolSize).isEqualTo(7)
                            assertThat(it.maxPoolSize).isEqualTo(15)
                        }
                }
        }

        @Test
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `creates default outboxTaskExecutor with virtual threads`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "spring.threads.virtual.enabled=true",
                ).run { context ->
                    val executor = context.getBean("outboxTaskExecutor")

                    assertThat(executor)
                        .isInstanceOfSatisfying(SimpleAsyncTaskExecutor::class.java) {
                            assertThat(it.concurrencyLimit).isEqualTo(-1)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-proc-")
                        }
                }
        }

        @Test
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `applies custom concurrency limit from properties`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "spring.threads.virtual.enabled=true",
                    "namastack.outbox.processing.executor-concurrency-limit=100",
                ).run { context ->
                    val executor = context.getBean("outboxTaskExecutor")

                    assertThat(executor)
                        .isInstanceOfSatisfying(SimpleAsyncTaskExecutor::class.java) {
                            assertThat(it.concurrencyLimit).isEqualTo(100)
                        }
                }
        }
    }

    @Nested
    @DisplayName("Scheduler Configuration")
    inner class SchedulerConfiguration {
        @Test
        fun `creates default outboxDefaultScheduler with pool size 1`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    val scheduler = context.getBean("outboxDefaultScheduler")

                    assertThat(scheduler)
                        .isInstanceOfSatisfying(ThreadPoolTaskScheduler::class.java) {
                            assertThat(it.scheduledThreadPoolExecutor.corePoolSize).isEqualTo(1)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-scheduler-")
                        }
                }
        }

        @Test
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `creates default outboxDefaultScheduler with virtual threads`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "spring.threads.virtual.enabled=true",
                ).run { context ->
                    val scheduler = context.getBean("outboxDefaultScheduler")

                    assertThat(scheduler)
                        .isInstanceOfSatisfying(SimpleAsyncTaskScheduler::class.java) {
                            assertThat(it.concurrencyLimit).isEqualTo(1)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-scheduler-")
                        }
                }
        }

        @Test
        fun `creates default outboxHeartbeatScheduler with pool size 1`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    val scheduler = context.getBean("outboxHeartbeatScheduler")

                    assertThat(scheduler)
                        .isInstanceOfSatisfying(ThreadPoolTaskScheduler::class.java) {
                            assertThat(it.scheduledThreadPoolExecutor.corePoolSize).isEqualTo(1)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-heartbeat-")
                        }
                }
        }

        @Test
        @EnabledForJreRange(min = JRE.JAVA_21)
        fun `creates default outboxHeartbeatScheduler with virtual threads`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "spring.threads.virtual.enabled=true",
                ).run { context ->
                    val scheduler = context.getBean("outboxHeartbeatScheduler")

                    assertThat(scheduler)
                        .isInstanceOfSatisfying(SimpleAsyncTaskScheduler::class.java) {
                            assertThat(it.concurrencyLimit).isEqualTo(1)
                            assertThat(it.threadNamePrefix).isEqualTo("outbox-heartbeat-")
                        }
                }
        }

        @Test
        fun `outboxHeartbeatScheduler is separate from outboxDefaultScheduler`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    val defaultScheduler = context.getBean("outboxDefaultScheduler")
                    val heartbeatScheduler = context.getBean("outboxHeartbeatScheduler")

                    assertThat(heartbeatScheduler).isNotSameAs(defaultScheduler)
                }
        }
    }

    @Nested
    @DisplayName("Dispatch Configuration")
    inner class DispatchConfiguration {
        @Test
        fun `creates batch key dispatcher by default`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(keyDispatcher(context)).isInstanceOf(BatchKeyDispatcher::class.java)
                }
        }

        @Test
        fun `creates continuous key dispatcher when configured`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues("namastack.outbox.polling.dispatch-mode=continuous")
                .run { context ->
                    val dispatcher = keyDispatcher(context)
                    assertThat(dispatcher).isInstanceOf(ContinuousKeyDispatcher::class.java)
                    assertThat(ReflectionTestUtils.getField(dispatcher, "trigger"))
                        .isSameAs(context.getBean<OutboxPollingTrigger>())
                }
        }

        @Test
        fun `fails on unsupported dispatch mode`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues("namastack.outbox.polling.dispatch-mode=parallel")
                .run { context ->
                    assertThat(context).hasFailed()
                    assertThat(context.startupFailure)
                        .rootCause()
                        .hasMessageContaining("Unsupported dispatch-mode: parallel")
                }
        }
    }

    private fun keyDispatcher(context: ApplicationContext): OutboxKeyDispatcher =
        ReflectionTestUtils.getField(
            context.getBean<OutboxProcessingScheduler>(),
            "keyDispatcher",
        ) as OutboxKeyDispatcher

    @Nested
    @DisplayName("Polling Configuration")
    inner class PollingConfiguration {
        @Test
        fun `creates fixed trigger by default`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxPollingTrigger::class.java)
                    assertThat(context.getBean<OutboxPollingTrigger>())
                        .isInstanceOf(FixedPollingTrigger::class.java)
                }
        }

        @Test
        fun `creates fixed trigger with deprecated property`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.polling.fixed.interval=4000ms",
                ).run { context ->
                    assertThat(context).hasSingleBean(OutboxPollingTrigger::class.java)
                    val trigger = context.getBean<OutboxPollingTrigger>()

                    assertThat(trigger).isInstanceOf(FixedPollingTrigger::class.java)

                    val last = Instant.parse("2026-01-01T00:00:00Z")
                    val ctx = mockk<TriggerContext>(relaxed = true)
                    every { ctx.lastCompletion() } returns last
                    val next = trigger.nextExecution(ctx)
                    assertThat(next).isEqualTo(last.plusMillis(4000))
                }
        }

        @Test
        fun `creates adaptive trigger when configured`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.polling.trigger=adaptive",
                    "namastack.outbox.polling.adaptive.min-interval=2000",
                    "namastack.outbox.polling.adaptive.max-interval=80000",
                    "namastack.outbox.polling.batch-size=100",
                ).run { context ->
                    assertThat(context).hasSingleBean(OutboxPollingTrigger::class.java)
                    assertThat(context.getBean<OutboxPollingTrigger>())
                        .isInstanceOf(AdaptivePollingTrigger::class.java)
                }
        }

        @Test
        fun `fails when adaptive min interval is below one millisecond`() {
            contextRunner
                .withUserConfiguration(MinimalTestConfig::class.java)
                .withPropertyValues(
                    "namastack.outbox.polling.trigger=adaptive",
                    "namastack.outbox.polling.adaptive.min-interval=500us",
                ).run { context ->
                    assertThat(context).hasFailed()
                    assertThat(context.startupFailure)
                        .rootCause()
                        .hasMessageContaining("min-interval must be at least 1ms")
                }
        }

        @Test
        fun `uses custom trigger when provided`() {
            contextRunner
                .withUserConfiguration(ConfigWithCustomTrigger::class.java)
                .run { context ->
                    assertThat(context).hasSingleBean(OutboxPollingTrigger::class.java)
                    assertThat(context.getBean<OutboxPollingTrigger>())
                        .isEqualTo(ConfigWithCustomTrigger.outboxPollingTrigger)
                }
        }
    }

    @Configuration
    private class ConfigWithProcessingGroupHandler : MinimalTestConfig() {
        @Bean
        fun groupedHandler(): OutboxTypedHandler<String> =
            object : OutboxTypedHandler<String> {
                override fun getTypedHandlerIdentity() = OutboxHandlerIdentity("orders.invoice")

                override fun getTypedHandlerProcessingGroup() = "billing"

                override fun handle(
                    payload: String,
                    metadata: OutboxRecordMetadata,
                ) = Unit
            }
    }

    @Configuration
    private class MinimalTestConfig {
        @Bean
        fun outboxRecordRepository() = mockk<OutboxRecordRepository>(relaxed = true)

        @Bean
        fun partitionAssignmentRepository() = mockk<PartitionAssignmentRepository>(relaxed = true)

        @Bean
        fun outboxInstanceRepository() =
            mockk<OutboxInstanceRepository>(relaxed = true).apply {
                every { findActiveInstances() } returns listOf(mockk<OutboxInstance>(relaxed = true))
            }
    }

    @Configuration
    private class ConfigWithCustomClock : MinimalTestConfig() {
        @Bean
        fun clock(): Clock = Clock.fixed(Instant.parse("2020-02-02T00:00:00Z"), ZoneId.systemDefault())
    }

    @Configuration
    private class ConfigWithCustomRetryPolicy : MinimalTestConfig() {
        @Bean
        fun outboxRetryPolicy() =
            OutboxRetryPolicy
                .builder()
                .maxRetries(maxRetries = 3)
                .fixedBackOff(delay = Duration.ofSeconds(1))
                .build()
    }

    @Configuration
    private class ConfigWithoutRepository {
        @Bean
        fun partitionAssignmentRepository() = mockk<PartitionAssignmentRepository>(relaxed = true)

        @Bean
        fun outboxInstanceRepository() = mockk<OutboxInstanceRepository>(relaxed = true)
    }

    @Configuration
    private class ConfigWithCustomTrigger : MinimalTestConfig() {
        companion object {
            val outboxPollingTrigger = mockk<OutboxPollingTrigger>(relaxed = true)
        }

        @Bean
        fun outboxPollingTrigger() = outboxPollingTrigger
    }

    @Configuration
    private class ConfigWithCustomChannelNameProvider : MinimalTestConfig() {
        @Bean
        fun outboxChannelNameProvider(): OutboxChannelNameProvider = provider

        companion object {
            val provider = OutboxChannelNameProvider { "orders" }
        }
    }

    @Configuration
    private class ConfigWithOutboxDependentInstrumentation : MinimalTestConfig() {
        @Bean
        fun outboxInstrumentation(outbox: Outbox): OutboxInstrumentation {
            checkNotNull(outbox)
            return OutboxInstrumentation.NOOP
        }
    }

    @Configuration
    private class ConfigWithOutboxDependentChannelNameProvider : MinimalTestConfig() {
        @Bean
        fun outboxChannelNameProvider(outbox: Outbox): OutboxChannelNameProvider {
            checkNotNull(outbox)
            return OutboxChannelNameProvider { "orders" }
        }
    }

    @Configuration
    private class ConfigWithOutboxDependentContextProvider : MinimalTestConfig() {
        @Bean
        fun outboxContextProvider(outbox: Outbox): OutboxContextProvider {
            checkNotNull(outbox)
            return object : OutboxContextProvider {
                override fun provide(): Map<String, String> = mapOf("source" to "outbox")
            }
        }
    }

    @Configuration
    private class ConfigWithOrderedInstrumentations : MinimalTestConfig() {
        @Bean
        fun outerInstrumentation(): OutboxInstrumentation = instrumentation("outer", 1)

        @Bean
        fun innerInstrumentation(): OutboxInstrumentation = instrumentation("inner", 2)

        @Bean
        fun orderedHandler(): OutboxTypedHandler<OutboxRecordTestFactory.CreatedEvent> =
            object : OutboxTypedHandler<OutboxRecordTestFactory.CreatedEvent> {
                override fun getTypedHandlerIdentity() = OutboxHandlerIdentity("ordered-handler")

                override fun handle(
                    payload: OutboxRecordTestFactory.CreatedEvent,
                    metadata: OutboxRecordMetadata,
                ) {
                    events += "handler.action"
                }
            }

        private fun instrumentation(
            name: String,
            order: Int,
        ): OutboxInstrumentation =
            object : OutboxInstrumentation, Ordered {
                override fun getOrder(): Int = order

                override fun schedule(
                    invocation: OutboxScheduleInvocation,
                    action: () -> Unit,
                ) {
                    events += "$name.schedule.before"
                    try {
                        action()
                    } finally {
                        events += "$name.schedule.after"
                    }
                }

                override fun processRecord(
                    invocation: OutboxRecordProcessingInvocation,
                    action: () -> OutboxRecordProcessingOutcome,
                ): OutboxRecordProcessingOutcome {
                    events += "$name.record.before"
                    return try {
                        action()
                    } finally {
                        events += "$name.record.after"
                    }
                }

                override fun invokeHandler(
                    invocation: OutboxHandlerInvocation,
                    action: () -> Unit,
                ) {
                    events += "$name.handler.before"
                    try {
                        action()
                    } finally {
                        events += "$name.handler.after"
                    }
                }
            }

        companion object {
            val events = mutableListOf<String>()
        }
    }

    private class ExecutorProbe(
        private val executor: TaskExecutor,
        private val phase: Int,
    ) : SmartLifecycle {
        var ranOnStart = false
            private set

        private var running = false

        override fun start() {
            val done = CountDownLatch(1)
            executor.execute { done.countDown() }
            ranOnStart = done.await(2, TimeUnit.SECONDS)
            running = true
        }

        override fun stop() {
            running = false
        }

        override fun isRunning(): Boolean = running

        override fun getPhase(): Int = phase
    }
}

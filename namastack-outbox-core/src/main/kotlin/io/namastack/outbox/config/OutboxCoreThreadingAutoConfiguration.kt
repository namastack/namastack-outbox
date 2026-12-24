package io.namastack.outbox.config

import io.namastack.outbox.OutboxProperties
import io.namastack.outbox.runtime.toRuntimeSettings
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.autoconfigure.condition.ConditionalOnThreading
import org.springframework.boot.task.SimpleAsyncTaskExecutorBuilder
import org.springframework.boot.task.SimpleAsyncTaskSchedulerBuilder
import org.springframework.boot.task.ThreadPoolTaskExecutorBuilder
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder
import org.springframework.boot.thread.Threading
import org.springframework.context.annotation.Bean
import org.springframework.core.task.SimpleAsyncTaskExecutor
import org.springframework.scheduling.concurrent.SimpleAsyncTaskScheduler
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler

@AutoConfiguration
@ConditionalOnSingleRuntimeMode
@ConditionalOnProperty(name = ["namastack.outbox.enabled"], havingValue = "true", matchIfMissing = true)
class OutboxCoreThreadingAutoConfiguration {
    private companion object {
        /**
         * Below the phase of every outbox lifecycle bean: the executor and the polling scheduler run
         * before they start and until they have stopped. A starting coordinator may wait for a run
         * that needs the executor, and a closing context must cancel the active run before the
         * polling scheduler waits for it.
         */
        const val THREAD_POOL_PHASE = -1
    }

    @Bean("outboxTaskExecutor", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxTaskExecutor"])
    @ConditionalOnThreading(Threading.PLATFORM)
    fun outboxTaskExecutor(
        builder: ThreadPoolTaskExecutorBuilder,
        properties: OutboxProperties,
    ): ThreadPoolTaskExecutor =
        builder
            .corePoolSize(properties.toRuntimeSettings().processing.executorCorePoolSize)
            .maxPoolSize(properties.toRuntimeSettings().processing.executorMaxPoolSize)
            .threadNamePrefix("outbox-proc-")
            .build()
            .also { it.phase = THREAD_POOL_PHASE }

    @Bean("outboxTaskExecutor", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxTaskExecutor"])
    @ConditionalOnThreading(Threading.VIRTUAL)
    fun outboxTaskExecutorVirtualThreads(
        builder: SimpleAsyncTaskExecutorBuilder,
        properties: OutboxProperties,
    ): SimpleAsyncTaskExecutor =
        builder
            .concurrencyLimit(properties.toRuntimeSettings().processing.executorConcurrencyLimit)
            .threadNamePrefix("outbox-proc-")
            .build()

    @Bean("outboxDefaultScheduler", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxDefaultScheduler"])
    @ConditionalOnThreading(Threading.PLATFORM)
    fun outboxDefaultScheduler(builder: ThreadPoolTaskSchedulerBuilder): ThreadPoolTaskScheduler =
        builder
            .poolSize(1)
            .threadNamePrefix("outbox-scheduler-")
            .build()
            .also { it.phase = THREAD_POOL_PHASE }

    @Bean("outboxDefaultScheduler", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxDefaultScheduler"])
    @ConditionalOnThreading(Threading.VIRTUAL)
    fun outboxDefaultSchedulerVirtualThreads(builder: SimpleAsyncTaskSchedulerBuilder): SimpleAsyncTaskScheduler =
        builder
            .concurrencyLimit(1)
            .threadNamePrefix("outbox-scheduler-")
            .build()

    @Bean("outboxHeartbeatScheduler", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxHeartbeatScheduler"])
    @ConditionalOnThreading(Threading.PLATFORM)
    fun outboxHeartbeatScheduler(builder: ThreadPoolTaskSchedulerBuilder): ThreadPoolTaskScheduler =
        builder
            .poolSize(1)
            .threadNamePrefix("outbox-heartbeat-")
            .build()

    @Bean("outboxHeartbeatScheduler", autowireCandidate = false)
    @ConditionalOnMissingBean(name = ["outboxHeartbeatScheduler"])
    @ConditionalOnThreading(Threading.VIRTUAL)
    fun outboxHeartbeatSchedulerVirtualThreads(builder: SimpleAsyncTaskSchedulerBuilder): SimpleAsyncTaskScheduler =
        builder
            .concurrencyLimit(1)
            .threadNamePrefix("outbox-heartbeat-")
            .build()
}

package io.namastack.outbox.dispatch

import io.mockk.mockk
import io.namastack.outbox.runtime.OutboxRuntimeSettings
import io.namastack.outbox.runtime.OutboxRuntimeSettings.Polling.DispatchMode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.task.SyncTaskExecutor
import java.time.Clock

class OutboxKeyDispatcherFactoryTest {
    @Test
    fun `creates batch key dispatcher for batch mode`() {
        assertThat(create(DispatchMode.BATCH)).isInstanceOf(BatchKeyDispatcher::class.java)
    }

    @Test
    fun `creates continuous key dispatcher for continuous mode`() {
        assertThat(create(DispatchMode.CONTINUOUS)).isInstanceOf(ContinuousKeyDispatcher::class.java)
    }

    private fun create(mode: DispatchMode): OutboxKeyDispatcher =
        OutboxKeyDispatcherFactory.create(
            settings = OutboxRuntimeSettings(polling = OutboxRuntimeSettings.Polling(dispatchMode = mode)),
            trigger = mockk(relaxed = true),
            recordRepository = mockk(relaxed = true),
            recordProcessorChainInvoker = mockk(relaxed = true),
            taskExecutor = SyncTaskExecutor(),
            clock = Clock.systemUTC(),
            isRebalanceDue = { false },
        )
}

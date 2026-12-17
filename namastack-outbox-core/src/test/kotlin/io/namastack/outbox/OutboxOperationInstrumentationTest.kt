package io.namastack.outbox

import io.mockk.every
import io.mockk.mockk
import io.namastack.outbox.context.OutboxContextCollector
import io.namastack.outbox.handler.assembly.HandlerRegistration
import io.namastack.outbox.handler.invoker.OutboxFallbackHandlerInvoker
import io.namastack.outbox.handler.invoker.OutboxHandlerInvoker
import io.namastack.outbox.handler.method.fallback.OutboxFallbackHandlerMethod
import io.namastack.outbox.handler.method.handler.TypedHandlerMethod
import io.namastack.outbox.handler.registry.OutboxHandlerRegistry
import io.namastack.outbox.instrumentation.OutboxHandlerInvocation
import io.namastack.outbox.instrumentation.OutboxHandlerKind
import io.namastack.outbox.instrumentation.OutboxInstrumentation
import io.namastack.outbox.instrumentation.OutboxScheduleInvocation
import io.namastack.outbox.retry.OutboxRetryPolicy
import io.namastack.outbox.retry.OutboxRetryPolicyRegistry
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger

class OutboxOperationInstrumentationTest {
    @BeforeEach
    fun setUpTransactionState() {
        TransactionSynchronizationManager.setActualTransactionActive(true)
    }

    @AfterEach
    fun clearTransactionState() {
        TransactionSynchronizationManager.clear()
    }

    @Test
    fun `instruments every schedule overload exactly once with documented key semantics`() {
        val scheduleInvocations = mutableListOf<OutboxScheduleInvocation>()
        val instrumentationResolutions = AtomicInteger()
        val channelNameProviderResolutions = AtomicInteger()
        val instrumentation =
            instrumentation(
                schedule = { invocation, action ->
                    scheduleInvocations += invocation
                    action()
                },
            )
        val contextCollector = mockk<OutboxContextCollector>()
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val recordRepository = mockk<OutboxRecordRepository>(relaxed = true)
        every { contextCollector.collectContext() } returns emptyMap()
        every { handlerRegistry.getHandlersForPayloadType(any()) } returns emptyList()
        every { handlerRegistry.getGenericHandlers(any(), any()) } returns emptyList()
        val outbox =
            OutboxService(
                contextCollector = contextCollector,
                handlerRegistry = handlerRegistry,
                outboxRecordRepository = recordRepository,
                clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                instrumentationSupplier = {
                    instrumentationResolutions.incrementAndGet()
                    instrumentation
                },
                channelNameProviderSupplier = {
                    channelNameProviderResolutions.incrementAndGet()
                    OutboxChannelNameProvider { "orders" }
                },
            )
        val payload = SchedulePayload("created")
        val batch = listOf(payload, SchedulePayload("paid"))
        val notBefore = Instant.parse("2026-01-02T00:00:00Z")

        outbox.schedule(payload, "order-1", mapOf("tenant" to "north"))
        outbox.schedule(payload, "order-2")
        outbox.schedule(payload, "order-3", notBefore)
        outbox.schedule(payload, "order-4", mapOf("tenant" to "north"), notBefore)
        outbox.schedule(payload, mapOf("tenant" to "south"))
        outbox.schedule(payload)
        outbox.scheduleMany(batch)
        outbox.scheduleMany(batch) { "order-5" }

        assertThat(scheduleInvocations.map { it.recordKey })
            .containsExactly(
                "order-1",
                "order-2",
                "order-3",
                "order-4",
                "auto-generated",
                "auto-generated",
                "batch",
                "batch",
            )
        assertThat(scheduleInvocations.map { it.channel }).containsOnly("orders")
        assertThat(scheduleInvocations.dropLast(2).map { it.payload }).containsOnly(payload)
        assertThat(scheduleInvocations.takeLast(2)).allSatisfy { assertThat(it.payload).isSameAs(batch) }
        assertThat(instrumentationResolutions).hasValue(1)
        assertThat(channelNameProviderResolutions).hasValue(1)
    }

    @Test
    fun `instruments the primary handler invocation`() {
        val events = mutableListOf<String>()
        val processInvocations = mutableListOf<OutboxHandlerInvocation>()
        val instrumentation = recordingProcessInstrumentation(events, processInvocations)
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val handler = mockk<TypedHandlerMethod>()
        val record = record()
        every { handlerRegistry.getHandlerById("handler-1") } returns handler
        every { handler.invoke(any(), any()) } answers {
            events += "handler"
        }
        val invoker =
            OutboxHandlerInvoker(
                handlerRegistry = handlerRegistry,
                instrumentationSupplier = { instrumentation },
                channelNameProviderSupplier = { OutboxChannelNameProvider { "orders" } },
            )

        invoker.dispatch(record)

        assertThat(events).containsExactly("before", "handler", "after")
        assertThat(processInvocations).hasSize(1)
        assertThat(processInvocations.single().record).isSameAs(record)
        assertThat(processInvocations.single().handlerKind).isEqualTo(OutboxHandlerKind.PRIMARY)
        assertThat(processInvocations.single().channel).isEqualTo("orders")
    }

    @Test
    fun `instruments the fallback handler invocation`() {
        val events = mutableListOf<String>()
        val processInvocations = mutableListOf<OutboxHandlerInvocation>()
        val instrumentation = recordingProcessInstrumentation(events, processInvocations)
        val retryPolicyRegistry = mockk<OutboxRetryPolicyRegistry>()
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val retryPolicy = mockk<OutboxRetryPolicy>()
        val fallbackHandler = mockk<OutboxFallbackHandlerMethod>()
        val record = record(failureException = IllegalStateException("primary failed"))
        every { retryPolicyRegistry.getByHandlerId("handler-1") } returns retryPolicy
        every { retryPolicy.maxRetries() } returns 3
        every { retryPolicy.shouldRetry(any()) } returns false
        every { handlerRegistry.getRegistrationById("handler-1") } returns
            HandlerRegistration(
                beanName = "handler",
                primary = mockk(),
                fallback = fallbackHandler,
                explicitRetryPolicy = null,
            )
        every { fallbackHandler.invoke(any(), any()) } answers {
            events += "handler"
        }
        val invoker =
            OutboxFallbackHandlerInvoker(
                retryPolicyRegistry = retryPolicyRegistry,
                handlerRegistry = handlerRegistry,
                instrumentationSupplier = { instrumentation },
                channelNameProviderSupplier = { OutboxChannelNameProvider { "payments" } },
            )

        invoker.dispatch(record)

        assertThat(events).containsExactly("before", "handler", "after")
        assertThat(processInvocations).hasSize(1)
        assertThat(processInvocations.single().record).isSameAs(record)
        assertThat(processInvocations.single().handlerKind).isEqualTo(OutboxHandlerKind.FALLBACK)
        assertThat(processInvocations.single().channel).isEqualTo("payments")
    }

    @Test
    fun `does not instrument a primary handler that cannot be resolved`() {
        val processInvocations = mutableListOf<OutboxHandlerInvocation>()
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val record = record()
        every { handlerRegistry.getHandlerById("handler-1") } returns null
        val invoker =
            OutboxHandlerInvoker(
                handlerRegistry = handlerRegistry,
                instrumentationSupplier = {
                    recordingProcessInstrumentation(mutableListOf(), processInvocations)
                },
            )

        assertThatThrownBy { invoker.dispatch(record) }
            .isInstanceOf(OutboxHandlerNotFoundException::class.java)

        assertThat(processInvocations).isEmpty()
    }

    @Test
    fun `does not instrument fallback preparation failures`() {
        val processInvocations = mutableListOf<OutboxHandlerInvocation>()
        val retryPolicyRegistry = mockk<OutboxRetryPolicyRegistry>()
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val record = record()
        val invoker =
            OutboxFallbackHandlerInvoker(
                retryPolicyRegistry = retryPolicyRegistry,
                handlerRegistry = handlerRegistry,
                instrumentationSupplier = {
                    recordingProcessInstrumentation(mutableListOf(), processInvocations)
                },
            )

        assertThatThrownBy { invoker.dispatch(record) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("Expected failure exception in record ${record.id} but found none")

        assertThat(processInvocations).isEmpty()
    }

    @Test
    fun `does not instrument a skipped null payload`() {
        val processInvocations = mutableListOf<OutboxHandlerInvocation>()
        val handlerRegistry = mockk<OutboxHandlerRegistry>()
        val invoker =
            OutboxHandlerInvoker(
                handlerRegistry = handlerRegistry,
                instrumentationSupplier = {
                    recordingProcessInstrumentation(mutableListOf(), processInvocations)
                },
            )

        invoker.dispatch(record(payload = null))

        assertThat(processInvocations).isEmpty()
    }

    private fun recordingProcessInstrumentation(
        events: MutableList<String>,
        invocations: MutableList<OutboxHandlerInvocation>,
    ): OutboxInstrumentation =
        instrumentation(
            invokeHandler = { invocation, action ->
                invocations += invocation
                events += "before"
                try {
                    action()
                } finally {
                    events += "after"
                }
            },
        )

    private fun instrumentation(
        schedule: (OutboxScheduleInvocation, () -> Unit) -> Unit = { _, action -> action() },
        invokeHandler: (OutboxHandlerInvocation, () -> Unit) -> Unit = { _, action -> action() },
    ): OutboxInstrumentation =
        object : OutboxInstrumentation {
            override fun schedule(
                invocation: OutboxScheduleInvocation,
                action: () -> Unit,
            ) = schedule(invocation, action)

            override fun invokeHandler(
                invocation: OutboxHandlerInvocation,
                action: () -> Unit,
            ) = invokeHandler(invocation, action)
        }

    private fun record(
        payload: String? = "payload",
        failureException: Throwable? = null,
    ): OutboxRecord<String?> {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        return OutboxRecord.restore(
            id = "record-1",
            recordKey = "order-1",
            payload = payload,
            context = emptyMap(),
            createdAt = now,
            status = OutboxRecordStatus.NEW,
            completedAt = null,
            failureCount = if (failureException == null) 0 else 1,
            failureException = failureException,
            failureReason = failureException?.message,
            partition = 1,
            nextRetryAt = now,
            handlerId = "handler-1",
        )
    }

    private data class SchedulePayload(
        val state: String,
    )
}

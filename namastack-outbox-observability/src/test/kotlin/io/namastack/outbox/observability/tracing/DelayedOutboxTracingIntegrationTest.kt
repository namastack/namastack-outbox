package io.namastack.outbox.observability.tracing

import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext
import io.micrometer.tracing.otel.bridge.OtelPropagator
import io.micrometer.tracing.otel.bridge.OtelTracer
import io.mockk.every
import io.mockk.mockk
import io.namastack.outbox.Outbox
import io.namastack.outbox.OutboxProcessingScheduler
import io.namastack.outbox.OutboxRecordRepository
import io.namastack.outbox.handler.OutboxRecordMetadata
import io.namastack.outbox.handler.OutboxTypedHandler
import io.namastack.outbox.observability.OutboxMetricKeyNames
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.getBean
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.micrometer.metrics.autoconfigure.system.SystemMetricsAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.TaskScheduler
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class DelayedOutboxTracingIntegrationTest {
    private val contextRunner = ApplicationContextRunner().withUserConfiguration(TestApplication::class.java)
    private val outcomeKey = AttributeKey.stringKey(OutboxMetricKeyNames.LowCardinality.PROCESSING_OUTCOME)
    private val attemptKey = AttributeKey.stringKey(OutboxMetricKeyNames.HighCardinality.DELIVERY_ATTEMPT)

    @Test
    fun `delayed delivery and retry share the original scheduling span`() {
        contextRunner.run { context ->
            assertThat(context).hasNotFailed()
            val repository = context.getBean<OutboxRecordRepository>()
            val notBefore = context.getBean<Clock>().instant().plusSeconds(3600)

            context.scheduleReminder(notBefore)
            val spans = context.getBean<InMemorySpanExporter>().finishedSpanItems
            assertThat(spans.map { it.name }).containsExactly("outbox schedule", "producer")

            val (schedule, producer) = spans
            assertChildOf(schedule, producer)
            assertThat(repository.findPendingRecords().single().context)
                .containsEntry("tenant", "north")
                .containsEntry("traceparent", schedule.traceparent())

            assertThat(context.pollAt(notBefore.minusSeconds(1))).isEmpty()

            val firstAttempt = context.pollAt(notBefore)
            assertAttemptTrace(firstAttempt, schedule, attemptNumber = 1, outcome = "retry_scheduled")

            val retry = repository.findPendingRecords().single()
            assertThat(retry.failureCount).isEqualTo(1)
            assertThat(retry.nextRetryAt).isAfter(notBefore)

            val secondAttempt = context.pollAt(retry.nextRetryAt)
            assertAttemptTrace(secondAttempt, schedule, attemptNumber = 2, outcome = "completed")
        }
    }

    private fun ApplicationContext.scheduleReminder(notBefore: Instant) {
        val outbox = getBean<Outbox>()
        Observation.createNotStarted("producer", getBean<ObservationRegistry>()).observe {
            getBean<TransactionTemplate>().executeWithoutResult {
                outbox.schedule(
                    payload = "reminder",
                    key = "order-1",
                    additionalContext = mapOf("tenant" to "north"),
                    notBefore = notBefore,
                )
            }
        }
    }

    private fun ApplicationContext.pollAt(time: Instant): List<SpanData> {
        val clock = getBean<Clock>()
        val exporter = getBean<InMemorySpanExporter>()
        every { clock.instant() } returns time
        exporter.reset()
        getBean<OutboxProcessingScheduler>().process()
        return exporter.finishedSpanItems
    }

    private fun assertAttemptTrace(
        spans: List<SpanData>,
        schedule: SpanData,
        attemptNumber: Int,
        outcome: String,
    ) {
        assertThat(spans.map { it.name }).containsExactly("outbox process", "outbox record attempt")
        val (handler, attempt) = spans
        assertChildOf(attempt, schedule)
        assertChildOf(handler, attempt)
        assertThat(attempt.attributes[outcomeKey]).isEqualTo(outcome)
        assertThat(attempt.attributes[attemptKey]).isEqualTo(attemptNumber.toString())
        assertThat(handler.attributes[attemptKey]).isEqualTo(attemptNumber.toString())
    }

    private fun assertChildOf(
        child: SpanData,
        parent: SpanData,
    ) {
        assertThat(child.traceId).isEqualTo(parent.traceId)
        assertThat(child.parentSpanId).isEqualTo(parent.spanId)
    }

    private fun SpanData.traceparent(): String = "00-$traceId-$spanId-${spanContext.traceFlags.asHex()}"

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = [SystemMetricsAutoConfiguration::class])
    class TestApplication {
        @Bean
        fun clock(): Clock =
            mockk {
                every { instant() } returns Instant.parse("2026-01-01T00:00:00Z")
                every { zone } returns ZoneOffset.UTC
            }

        // The test drives polling explicitly as the clock advances.
        @Bean("outboxDefaultScheduler", "outboxHeartbeatScheduler")
        fun taskScheduler(): TaskScheduler =
            mockk(relaxed = true) {
                every { clock } returns Clock.systemUTC()
            }

        @Bean
        fun exporter(): InMemorySpanExporter = InMemorySpanExporter.create()

        @Bean
        fun tracerProvider(exporter: InMemorySpanExporter): SdkTracerProvider =
            SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build()

        @Bean
        fun tracer(provider: SdkTracerProvider) = OtelTracer(provider.get("test"), OtelCurrentTraceContext()) {}

        @Bean
        fun propagator(provider: SdkTracerProvider) =
            OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), provider.get("test"))

        @Bean
        fun handler() =
            object : OutboxTypedHandler<String> {
                override fun handle(
                    payload: String,
                    metadata: OutboxRecordMetadata,
                ) {
                    check(metadata.isRetry) { "Fail the first delivery" }
                }
            }
    }
}

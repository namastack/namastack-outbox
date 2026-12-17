package io.namastack.demo

import io.namastack.outbox.OutboxProcessingScheduler
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.support.NoOpTaskScheduler
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

@SpringBootTest
@ExtendWith(OutputCaptureExtension::class)
class ExampleSmokeTest
    @Autowired
    constructor(
        private val scheduler: OutboxProcessingScheduler,
        private val clock: DemoClock,
    ) {
        @Test
        fun `each notice waits for its own preview to expire and be deleted`(output: CapturedOutput) {
            scheduler.process()
            assertThat(output.out)
                .contains("Created preview pr-42", "Created preview pr-43")
                .doesNotContain("Deleted preview", "Sent expiry notice")

            clock.advanceBySeconds(3)
            scheduler.process()
            assertThat(output.out)
                .containsSubsequence("Deleted preview pr-43", "Sent expiry notice for pr-43")
                .doesNotContain("Deleted preview pr-42", "Sent expiry notice for pr-42")

            clock.advanceBySeconds(5)
            scheduler.process()
            assertThat(output.out)
                .containsSubsequence("Deleted preview pr-42", "Sent expiry notice for pr-42")
        }

        @TestConfiguration(proxyBeanMethods = false)
        class TestConfig {
            @Bean
            fun clock() = DemoClock()

            // Only poll when the test advances the clock.
            @Bean("outboxDefaultScheduler", "outboxHeartbeatScheduler")
            fun taskScheduler() = NoOpTaskScheduler()
        }

        class DemoClock : Clock() {
            private var now = Instant.parse("2026-01-01T00:00:00Z")

            fun advanceBySeconds(seconds: Long) {
                now = now.plusSeconds(seconds)
            }

            override fun instant(): Instant = now

            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
        }
    }

package io.namastack.outbox.scheduling

import io.namastack.outbox.JdbcTestDatabase.MYSQL
import io.namastack.outbox.Outbox
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

@ResourceLock("jdbc-mysql")
class JdbcConcurrentSchedulingMySqlIntegrationTest : AbstractJdbcConcurrentSchedulingTest() {
    @Test
    @Transactional
    fun `scheduling fails when rounding exceeds the MySQL timestamp range`(
        @Autowired outbox: Outbox,
    ) {
        val notBefore = Instant.parse("2038-01-19T03:14:07.001Z")
        assertThatThrownBy { outbox.schedule("reminder", "key", notBefore) }
            .isInstanceOf(DataAccessException::class.java)
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            MYSQL.registerProperties(registry)
            // MySQL's TIMESTAMP limit is in UTC, independent of the test JVM's time zone.
            registry.add("spring.datasource.hikari.data-source-properties.connectionTimeZone") { "UTC" }
            registry.add("spring.datasource.hikari.data-source-properties.forceConnectionTimeZoneToSession") { "true" }
        }
    }
}

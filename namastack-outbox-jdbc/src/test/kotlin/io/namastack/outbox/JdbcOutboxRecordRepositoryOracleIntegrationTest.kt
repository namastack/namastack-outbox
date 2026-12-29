package io.namastack.outbox

import io.namastack.outbox.JdbcTestDatabase.ORACLE
import org.junit.jupiter.api.parallel.ResourceLock
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * Runs the JDBC repository integration checks against Oracle.
 *
 * @author Aleksander Zamojski
 */
@ResourceLock("jdbc-oracle")
class JdbcOutboxRecordRepositoryOracleIntegrationTest : AbstractJdbcOutboxRecordRepositoryIntegrationTest() {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerProperties(registry: DynamicPropertyRegistry) {
            ORACLE.registerProperties(registry)
            // Keep UUID ordering consistent with Kotlin's String comparison regardless of the test JVM's locale.
            registry.add("spring.datasource.hikari.connection-init-sql") { "ALTER SESSION SET NLS_SORT = BINARY" }
        }
    }
}

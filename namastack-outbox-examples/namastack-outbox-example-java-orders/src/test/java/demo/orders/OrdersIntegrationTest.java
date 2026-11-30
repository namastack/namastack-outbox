package demo.orders;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Import(OrdersIntegrationTest.PostgresConfiguration.class)
@SpringBootTest(properties = {
    "namastack.outbox.polling.fixed.interval=100ms",
    "namastack.outbox.retry.policy=fixed",
    "namastack.outbox.retry.fixed.delay=200ms",
    "namastack.outbox.retry.max-retries=1"
})
class OrdersIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    static class PostgresConfiguration {
        @Bean
        @ServiceConnection
        PostgreSQLContainer postgres() {
            return new PostgreSQLContainer("postgres:18-alpine");
        }
    }

    @Autowired OrderService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transaction;
    @MockitoSpyBean ShipmentHandlers handler;

    @Test
    void commitsOrderAndOutboxRecordTogether() {
        UUID id = transaction.execute(status -> {
            UUID orderId = service.placeOrder("BOOK-1");
            assertThat(orderCount(orderId)).isEqualTo(1);
            assertThat(recordCount(orderId)).isEqualTo(1);

            // An independent connection cannot see either uncommitted write.
            await().untilAsserted(() -> {
                assertThat(orderCount(orderId)).isZero();
                assertThat(recordCount(orderId)).isZero();
            });
            return orderId;
        });

        assertThat(orderCount(id)).isEqualTo(1);
        assertThat(recordCount(id)).isEqualTo(1);
    }

    @Test
    void rollsBackOrderAndOutboxRecordTogether() {
        UUID id = transaction.execute(status -> {
            UUID orderId = service.placeOrder("BOOK-2");
            assertThat(orderCount(orderId)).isEqualTo(1);
            assertThat(recordCount(orderId)).isEqualTo(1);
            status.setRollbackOnly();
            return orderId;
        });

        assertThat(orderCount(id)).isZero();
        assertThat(recordCount(id)).isZero();
    }

    @Test
    void processesCommittedOrderAsynchronously() {
        UUID id = service.placeOrder("BOOK-3");

        await().untilAsserted(() -> {
            assertThat(recordStatus(id)).isEqualTo("COMPLETED");
            assertThat(shipmentStatus(id)).isEqualTo("READY");
            verify(handler).handle(new OrderPlaced(id, "BOOK-3"));
        });
    }

    @Test
    void retriesFailedHandlerAndCompletesRecord() {
        doThrow(new IllegalStateException("Simulated transient failure"))
            .doCallRealMethod()
            .when(handler).handle(argThat((OrderPlaced event) -> event != null && event.sku().equals("RETRY")));

        UUID id = service.placeOrder("RETRY");

        await().untilAsserted(() -> {
            assertThat(recordStatus(id)).isEqualTo("COMPLETED");
            verify(handler, times(2)).handle(new OrderPlaced(id, "RETRY"));
        });
    }

    @Test
    void preparesThenCancelsShipmentForTheSameKey() {
        UUID cancelled = transaction.execute(status -> {
            UUID id = service.placeOrder("BOOK-4");
            service.cancelOrder(id);
            return id;
        });
        UUID other = service.placeOrder("BOOK-5");

        await().untilAsserted(() -> {
            assertThat(shipmentStatus(cancelled)).isEqualTo("CANCELLED");
            assertThat(shipmentStatus(other)).isEqualTo("READY");
            assertThat(jdbc.queryForList(
                "select status from outbox_record where record_key = ?", String.class, "order-" + cancelled))
                .containsExactly("COMPLETED", "COMPLETED");
            var sequence = inOrder(handler);
            sequence.verify(handler).handle(new OrderPlaced(cancelled, "BOOK-4"));
            sequence.verify(handler).handle(new OrderCancelled(cancelled));
        });
    }

    @Test
    void rollsBackCancellationAndItsOutboxRecordTogether() {
        UUID id = service.placeOrder("BOOK-6");
        transaction.executeWithoutResult(status -> {
            service.cancelOrder(id);
            assertThat(recordCount(id)).isEqualTo(2);
            status.setRollbackOnly();
        });

        assertThat(jdbc.queryForObject("select status from orders where id = ?", String.class, id))
            .isEqualTo("PLACED");
        assertThat(recordCount(id)).isEqualTo(1);
        await().untilAsserted(() -> assertThat(shipmentStatus(id)).isEqualTo("READY"));
    }

    private String shipmentStatus(UUID id) {
        return jdbc.queryForObject("select status from shipments where order_id = ?", String.class, id);
    }

    private long orderCount(UUID id) {
        return jdbc.queryForObject("select count(*) from orders where id = ?", Long.class, id);
    }

    private long recordCount(UUID id) {
        return jdbc.queryForObject(
            "select count(*) from outbox_record where record_key = ?", Long.class, "order-" + id);
    }

    private String recordStatus(UUID id) {
        return jdbc.queryForObject(
            "select status from outbox_record where record_key = ?", String.class, "order-" + id);
    }
}

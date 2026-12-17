package io.namastack.outbox;

import io.namastack.outbox.annotation.OutboxHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@OutboxIntegrationTest
@Import(JavaScheduleManyIntegrationTest.Handler.class)
class JavaScheduleManyIntegrationTest {
    @Autowired
    private Outbox outbox;

    @Autowired
    private OutboxRecordRepository repository;

    @Test
    void acceptsTypedListsLambdasAndMethodReferences() {
        List<OrderCreated> orders = List.of(new OrderCreated("first"), new OrderCreated("second"));

        outbox.scheduleMany(orders);
        var generated = repository.findPendingRecords().stream()
                .map(record -> UUID.fromString(record.getKey()))
                .toList();
        assertThat(generated).hasSize(2).doesNotHaveDuplicates();

        outbox.scheduleMany(orders, order -> "order-" + order.id());
        outbox.scheduleMany(orders, OrderCreated::id);

        var keys = repository.findPendingRecords().stream().map(OutboxRecord::getKey).toList();
        assertThat(keys).hasSize(6).contains("first", "second", "order-first", "order-second");
    }

    record OrderCreated(String id) {}

    static class Handler {
        @OutboxHandler
        public void handle(OrderCreated order) {}
    }

    @SpringBootApplication(proxyBeanMethods = false)
    static class TestApplication {}
}

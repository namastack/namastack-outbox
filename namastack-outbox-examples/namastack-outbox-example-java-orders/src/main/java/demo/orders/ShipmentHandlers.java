package demo.orders;

import io.namastack.outbox.annotation.OutboxHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class ShipmentHandlers {
    private static final Logger log = LoggerFactory.getLogger(ShipmentHandlers.class);

    private final JdbcTemplate jdbc;

    public ShipmentHandlers(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @OutboxHandler(id = "orders.prepare-shipment")
    public void handle(OrderPlaced event) {
        jdbc.update("insert into shipments (order_id, status) values (?, 'READY')", event.orderId());
        log.info("Prepared shipment for order {}", event.orderId());
    }

    @OutboxHandler(id = "orders.cancel-shipment")
    public void handle(OrderCancelled event) {
        int updated = jdbc.update(
            "update shipments set status = 'CANCELLED' where order_id = ?", event.orderId());
        if (updated != 1) {
            throw new IllegalStateException("Shipment missing for order " + event.orderId());
        }
        log.info("Cancelled shipment for order {}", event.orderId());
    }
}

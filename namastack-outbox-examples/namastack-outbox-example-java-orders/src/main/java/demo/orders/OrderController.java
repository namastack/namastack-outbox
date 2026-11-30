package demo.orders;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OrderController {
    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PostMapping("/orders/{sku}")
    @ResponseStatus(HttpStatus.CREATED)
    public Receipt place(@PathVariable("sku") String sku) {
        return new Receipt(orders.placeOrder(sku));
    }

    @PostMapping("/orders/{orderId}/cancel")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void cancel(@PathVariable("orderId") UUID orderId) {
        orders.cancelOrder(orderId);
    }

    public record Receipt(UUID orderId) {}
}

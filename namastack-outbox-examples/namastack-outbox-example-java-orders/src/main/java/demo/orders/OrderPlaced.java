package demo.orders;

import java.util.UUID;

public record OrderPlaced(UUID orderId, String sku) {}

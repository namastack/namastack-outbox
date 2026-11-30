# Orders and shipments with Namastack Outbox

A Java 17 Spring Boot 4.2.0 application using Namastack Outbox 2.0.0 and PostgreSQL 18. Install JDK 17 for the Gradle toolchain and Docker with Compose. The shell walkthrough also uses curl and jq. Start with a fresh demo database.

```bash
docker compose up -d --wait
./gradlew bootRun
```

In a second terminal, use `jq` to capture the first order ID, place a second order, and cancel the first. The second placement returns HTTP 201 and the cancellation returns HTTP 204.

```bash
ORDER_ID=$(curl -fsS -X POST http://localhost:8080/orders/BOOK-1 | jq -er '.orderId')
curl -i -X POST http://localhost:8080/orders/BOOK-2
curl -i -X POST "http://localhost:8080/orders/${ORDER_ID}/cancel"
```

After the worker logs both preparations and the cancellation, inspect the shipments.

```bash
docker compose exec -T postgres psql -U orders -d orders <<'SQL'
select o.sku, o.status as order_status, s.status as shipment_status
from orders o
left join shipments s on s.order_id = o.id
order by o.sku;
SQL
```

Expect `BOOK-1` to be `CANCELLED` in both tables and `BOOK-2` to be `PLACED` with a `READY` shipment. The example demonstrates ordering and retries. The shipment's plain insert requires duplicate handling before using this workflow in production.

Stop the application before running `docker compose down`. The datasource credentials are for this local demo.

Run the integration suite with `./gradlew test`. Spring Boot manages a separate PostgreSQL Testcontainer with a randomly assigned host port. Tests verify atomic commit, rollback, asynchronous shipment preparation, retry, same-key ordering, and cancellation rollback.

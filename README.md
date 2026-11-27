# Spring Boot microservices lab

Place an order for a book through the gateway. Follow its price lookup, stock reservation, and payment. Once the order is confirmed, watch a background worker create a shipment and record a notification. Use the same lab to see what happens when a downstream service fails.

The project expands the two-service Orders and Inventory starter. It uses Java 21, Spring Boot 3.5, Spring Cloud 2025.0, and Resilience4j. Payment, shipping, and notification use local simulations. Stateful services each own a file-backed H2 database.

## Run it on your machine

From the extracted `microservices-lab` folder, with JDK 21 or newer, Maven, and Python 3.9 or newer:

```bash
mvn package
python3 lab.py
```

On Windows you can run these commands in WSL or use `py -3 lab.py` with a Windows JDK. The launcher uses `JAVA_HOME` when set and otherwise looks for Java on `PATH`. When the launcher prints `Ready`, open [Eureka](http://127.0.0.1:8761) or send a request to the gateway. Press Ctrl+C to stop the stack. The launcher uses `data/` for checkout state and `logs/` for logs.

If Config Server exits at startup, the launcher prints the Java executable it used and the latest console output. In Windows Command Prompt, use `type logs\config-server-8888.console` to see the full output, `mvn -v` to see Maven's Java version, and `java -version` to check Java on `PATH`. If the log says port 8888 is already in use, run `py -3 lab.py --config-port 8889`. The launcher points every config client to the selected port.

| Application | Local port | What to read first |
| --- | --- | --- |
| Config Server | 8888 | `config-server/.../application.properties` and `config-repo/` |
| Eureka | 8761 | `discovery-server/.../application.properties` |
| API Gateway | 8080 | `config-repo/api-gateway.yml` and `GatewayAccessLog.java` |
| Orders | 8082 | `OrderController.java`, then `OrderService.java` |
| Catalog | 8083 | `CatalogController.java` |
| Inventory | 8081 | `InventoryService.java` |
| Payment | 8084 | `PaymentController.java` |
| Shipping | 8085 | `ShippingController.java` |
| Notification | 8086 | `NotificationController.java` |

## Step through checkout

```bash
BASE=http://127.0.0.1:8080
ORDER=11111111-1111-4111-8111-111111111111

curl -sS "$BASE/products/BOOK-101"
curl -sS "$BASE/stock/BOOK-101"
curl -i -X PUT "$BASE/orders/$ORDER" \
  -H 'Content-Type: application/json' \
  -d '{"sku":"BOOK-101","quantity":2}'
curl -sS "$BASE/orders/$ORDER"
```

Use a new UUID for each new order. A fresh database has ten units of each demo SKU. The Bash examples also work in WSL.

1. **Bootstrap.** The gateway and six business apps fetch configuration from the Config Server via `spring.config.import`. The server reads shared and service-specific YAML from `config-repo/` using its native backend. Try `curl -sS http://127.0.0.1:8888/order-service/default`. Restart the affected app after editing its config.
2. **Register and route.** The business apps register their instances and renew leases with Eureka. Gateway reads the registry and resolves `lb://order-service`. Orders uses Spring Cloud LoadBalancer to select a downstream instance for each attempt and an instrumented `RestClient` to send the request. Boot Actuator exposes local health probes. A cached service list can briefly contain a stopped instance, so caller-side timeouts and circuit breakers still matter.
3. **Save and price the order.** `OrderController` validates the body. `OrderRepository.insertPending` inserts the caller's UUID as the primary key. `OrderService` checks whether an existing ID has the same SKU and quantity, then snapshots Catalog's unit price in the Orders database. A changed payload on the same UUID returns HTTP 409.
4. **Reserve and charge.** Inventory stores one reservation decision per order and conditionally decrements stock in the same local transaction. Payment stores a single simulated decision per order. An explicit decline causes Orders to release that reservation, with a row lock preventing a second stock credit.
5. **Commit and dispatch.** `OrderRepository.finish` commits `CONFIRMED` and an outbox row together. `OutboxDispatcher` polls due rows and calls Shipping and then Notification. Each destination deduplicates by order UUID. If the destination committed just before its response was lost, another attempt reads the original result. Deferred outbox stages survive an Orders restart.

```mermaid
flowchart TB
    G["API Gateway"] --> O["Orders"]
    O --> C["Catalog"]
    O --> I["Inventory"]
    O --> P["Payment"]
    O --> B["Order outbox"]
    B -->|"Create shipment"| S["Shipping"]
    B -->|"After shipment succeeds"| N["Notification"]
```

### Inspect the results

```bash
curl -sS "http://127.0.0.1:8084/internal/payments/$ORDER"
curl -sS "http://127.0.0.1:8085/internal/shipments/$ORDER"
curl -sS "http://127.0.0.1:8086/internal/notifications/$ORDER"
curl -sS http://127.0.0.1:8082/actuator/health/readiness
curl -sS http://127.0.0.1:8082/actuator/metrics/resilience4j.circuitbreaker.state
```

Shipping and Notification can take a few seconds after confirmation. Those internal endpoints are reachable on the local JAR ports and from the Compose network. Gateway exposes only the configured Orders, Catalog, and Stock routes.

## Rehearse failure and recovery

| Scenario | What to do | Expected result |
| --- | --- | --- |
| Checkout succeeds | Use `BOOK-101` with available stock | The order is `CONFIRMED`. Shipment and notification appear asynchronously. |
| Duplicate request | Repeat the same UUID, SKU, and quantity | The saved result is returned. Stock and payment are applied once. |
| Order ID reused for different data | Change quantity on an existing UUID | HTTP 409. |
| Unknown SKU or insufficient stock | Use `UNKNOWN`, or request more than the available stock | The order is `REJECTED` and no payment is made. |
| Business decline | Use `BOOK-DECLINE` with available stock | The order is `REJECTED` and Inventory restores the held units. |
| Payment unavailable | Stop Payment. Place orders while stock is available. Restart Payment and repeat the original PUTs. | HTTP 202 with `PENDING` during the outage. Repeating the same PUT resumes checkout without reserving again. |
| Shipping unavailable | Stop Shipping, place an order and wait for a deferred outbox entry in the Orders log. Restart Shipping. | The order stays `CONFIRMED`. The worker automatically retries shipment and continues to notification. |
| Circuit breaker | Send repeated orders while Payment is unavailable | The breaker opens after at least four eligible logical calls when the failure rate reaches 50%. After six seconds, probe calls can enter half-open state. |
| Load balancing | Start a second Catalog JAR on port 8183, then repeat gateway product reads | The returned `instance` field alternates between the registered Catalog instances after discovery catches up. |

Run the included regression exercise in another terminal after packaging. It starts a separate copy on per-run ports and uses isolated databases:

```bash
python3 tests/smoke.py
```

To try Catalog load balancing manually from the project root while the local stack is running:

```bash
java -jar catalog-service/target/catalog-service-1.0.0.jar --server.port=8183
```

## Read the resilience and logging code

| Concept | Where it happens | Behavior in this lab |
| --- | --- | --- |
| Timeout | `HttpClients.java` | 500 ms to connect and a 900 ms HTTP request read timeout, set in central configuration. The gateway has a separate 10 s response timeout. |
| Retry | `DownstreamClients.call` | One retry on transport failures or downstream 5xx. The selected operations can be repeated safely with the same inputs. |
| Circuit breaker | `DownstreamClients.call` | A separate breaker per downstream service counts the final result after retries. Downstream 4xx responses are ignored by the breaker. Payment decline and insufficient stock are valid business responses. |
| Bulkhead | `DownstreamClients.call` | Four concurrent logical calls per downstream per Orders instance. Calls in excess of the limit fail fast. |
| Fallback | `OrderService.put` and `OutboxDispatcher` | An uncertain checkout stays pending. An uncertain dispatch is deferred with backoff. |
| Health and metrics | Actuator and Resilience4j | Inspect health, readiness, request metrics, and breaker state. |
| Structured logging and tracing | SLF4J, Spring Boot Logback, Micrometer | JSON log lines contain service, message and trace/span IDs when a span is active. Gateway logs routes and elapsed time. Trace context follows synchronous HTTP. Outbox processing has its own traces, linked in the logs by order UUID. |

## Docker Compose and observability

Run from the project root with Docker Desktop or Docker Engine plus the Compose plugin:

```bash
docker build -t microservices-lab:local .
docker compose --env-file observability.env --profile observability up -d
docker compose logs -f api-gateway order-service
```

For the Java applications alone, use `docker compose up -d`. Wait until gateway product reads succeed before starting the checkout. To reproduce an outage in Compose, run `docker compose stop payment-service` and later `docker compose start payment-service`, or substitute `shipping-service`.

- [Grafana](http://127.0.0.1:3000) starts with the local development login `admin/admin`. In Explore, select **Loki** and query `{job="microservices-lab"} | json`. Use `{job="microservices-lab"} |= "YOUR-ORDER-UUID" | json` to follow one order across the logs.
- [Prometheus](http://127.0.0.1:9090) scrapes Actuator. Try `resilience4j_circuitbreaker_state{name="payment",state="open"}`.
- [Jaeger](http://127.0.0.1:16686) receives OTLP traces. Find the checkout by service `api-gateway` or paste a trace ID from the logs. Sample rate is 100% for learning.
- Use `docker compose --env-file observability.env --profile observability down` to stop the stack. Named volumes keep the databases on normal shutdown.

## Interview recap

- **When would I retry?** Pair bounded timeouts with transient-error retries around an idempotent operation. A timeout can occur after the receiver commits, so repeat with the same operation ID.
- **Does Eureka replace Actuator or the breaker?** Eureka tracks instances, Actuator reports local health, and the caller's breaker limits calls when real traffic sees failures.
- **Why put an outbox row in the same transaction as the order?** A crash between committing the order and scheduling shipping would otherwise lose the work. Outbox delivery is at least once, so destination writes need idempotency.
- **How would this change for production?** Discuss durable shared databases per service, outbox claims or a CDC relay to Kafka, scheduled reconciliation of pending checkouts, and worker retry policies. Discuss Git-backed configuration, managed secrets, OAuth2/OIDC, and rate limiting at the edge. These are design discussion topics. The lab uses native configuration, loopback entry points, and a single Orders worker on its local database.

## References

- [Spring Cloud release train](https://spring.io/blog/2026/06/11/spring-cloud-2025-0-3-aka-northfields-has-been-released/)
- [Spring Cloud Config native backend](https://docs.spring.io/spring-cloud-config/reference/server/environment-repository/file-system-backend.html)
- [Spring Cloud Gateway properties](https://docs.spring.io/spring-cloud-gateway/reference/configprops.html)
- [Spring Boot tracing](https://docs.spring.io/spring-boot/3.5/reference/actuator/tracing.html)

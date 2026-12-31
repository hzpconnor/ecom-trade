# ecom-trade

Trade team services of the e-commerce platform, implemented against `ecom-contracts`
(conventions, topology, domain, events, demo data and the OpenAPI documents of the four services).

| Module | Database | Contents |
| --- | --- | --- |
| `cart-service` | Redis database 0 | cart CRUD with the documented limits, consumes `order.created` |
| `order-service` | postgres-a / `order` | order creation with five synchronous calls, status machine, outbox events, expiry, cancel and refund |
| `inventory-service` | postgres-a / `inventory` | stock and reservations, reserve / commit / release / restock from order events, demo stock seed |
| `payment-service` | postgres-c / `payment` | simulated cashier, refunds from `order.refund-requested`, expiry timer |

The parent POM is `com.xinxi.ecom:ecom-parent:1.0.0` from `ecom-platform`; shared code comes from
`ecom-commons` and `ecom-commons-test`. Both are resolved from the local Maven repository, so
`ecom-platform` must be installed once (`mvn -B install`) before the first build.

## Build and test

    mvn -B verify

Unit tests are named `*Test`, integration tests `*IT` (embedded PostgreSQL, Kafka and Redis, no
Docker). Every module has exactly one `@SpringBootTest` class that extends `AbstractInfraIT`.

## Image

    mvn -B package jib:buildTar -DskipTests
    sudo ctr -n k8s.io images import <module>/target/jib-image.tar
    sudo ctr -n k8s.io images rm docker.io/ecom/<module>:latest

The image is `docker.io/ecom/<module>:0.1.0`.

## Deploy

The manifests in `deploy/` are applied from the ECS control plane host:

    scp deploy/<service>.yaml ecs-user:~/
    ssh ecs-user 'kubectl apply -f ~/<service>.yaml'

Every service listens on 8080 and is reachable at
`http://<service>.ecom-app.svc.cluster.local:8080`.

## Layout of a module

    src/main/java/com/xinxi/ecom/<service>/
        <Service>Application.java
        client/      Feign clients, downstream DTOs and the circuit breaker gateway (order-service, payment-service)
        config/      infrastructure beans (Kafka error handler, cart ProcessedEventStore)
        event/       @KafkaListener consumers
        <domain>/    JPA entities and repositories
        service/     business logic
        web/         controllers and API DTOs
    src/main/resources/application.yaml      shared defaults + service document
    src/main/resources/db/migration/V1__init.sql

cart-service has no `client/`, no `service/` and no migration: its `cart/` package holds the DTOs and
the Redis access.

## Notes

- Downstream calls are wrapped in `@CircuitBreaker` (Resilience4j). The annotation creates its
  breakers in the resilience4j registry, so `application.yaml` repeats the thresholds of the
  `ecom-commons` `ResilienceAutoConfiguration` under `resilience4j.circuitbreaker.configs.default`.
  Without a fallback a downstream failure would surface as 500; the fallbacks of the gateways map
  every non-problem failure to 503 `DOWNSTREAM_UNAVAILABLE`. `ResilienceConfig` (order-service,
  payment-service) adds an ignore predicate to that configuration: a business answer (4xx) of a
  downstream service is not a failure and never opens a circuit. One breaker covers one endpoint; the
  three promotion-service calls of `OrderGateway` use `promotion-service-calculate`,
  `promotion-service-reserve` and `promotion-service-release`.
- `FeignCorrelationConfig` (order-service, payment-service) forwards the caller `X-Request-Id` to
  the downstream services. It also declares the JWT interceptor of ecom-commons, because the shared
  auto configuration backs off as soon as any `RequestInterceptor` bean exists.
- `ParameterExceptionHandler` (one per module) turns a malformed path variable, query parameter or
  missing header into 400 `VALIDATION_ERROR`; the shared `ApiExceptionHandler` would answer 500.
- Consumers wrap the shared `EventEnvelopeDeserializer` in Spring Kafka's
  `ErrorHandlingDeserializer`: a record that is not a valid envelope is logged by
  `KafkaErrorHandlerConfig` and skipped, instead of blocking the consumer group forever. Every
  module has an integration test for it.
- The cart stores `{"quantity":n,"addedAt":"..."}` per SKU field in the Redis hash
  `ecom:cart:{userId}` and keeps the consumer idempotency markers in Redis for seven days
  (`CartProcessedEventStore`). The `order.created` listener applies the cleanup first and writes the
  marker afterwards: there is no transaction that could hold both, so a cleanup that fails must leave
  no marker behind and the redelivery of the event has to be processed again.

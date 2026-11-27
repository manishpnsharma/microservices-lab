package demo.orders;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class DownstreamClients {
    private final RestClient client;
    private final LoadBalancerClient loadBalancer;
    private final URI catalog;
    private final URI inventory;
    private final URI payment;
    private final URI shipping;
    private final URI notification;
    private final CircuitBreakerRegistry breakers;
    private final BulkheadRegistry bulkheads;
    private final Retry retry;

    DownstreamClients(RestClient client, LoadBalancerClient loadBalancer,
                      @Value("${downstream.catalog-url}") URI catalogUrl,
                      @Value("${downstream.inventory-url}") URI inventoryUrl,
                      @Value("${downstream.payment-url}") URI paymentUrl,
                      @Value("${downstream.shipping-url}") URI shippingUrl,
                      @Value("${downstream.notification-url}") URI notificationUrl,
                      CircuitBreakerRegistry breakers, BulkheadRegistry bulkheads, RetryRegistry retries) {
        this.client = client;
        this.loadBalancer = loadBalancer;
        this.catalog = catalogUrl;
        this.inventory = inventoryUrl;
        this.payment = paymentUrl;
        this.shipping = shippingUrl;
        this.notification = notificationUrl;
        this.breakers = breakers;
        this.bulkheads = bulkheads;
        this.retry = retries.retry("idempotentHttp");
    }

    Optional<Long> priceFor(String sku) {
        try {
            return Optional.of(call("catalog", () -> {
                var product = client.get().uri(destination(catalog, "/products/{sku}", sku)).retrieve().body(Product.class);
                if (product == null || !sku.equals(product.sku()) || product.pricePaise() <= 0) {
                    throw new RestClientException("Invalid catalog response");
                }
                return product.pricePaise();
            }));
        } catch (Unavailable unavailable) {
            if (unavailable.getCause() instanceof HttpClientErrorException.NotFound) {
                return Optional.empty();
            }
            throw unavailable;
        }
    }

    InventoryOutcome reserve(Order order) {
        return call("inventory", () -> {
            var reservation = client.put().uri(destination(inventory, "/internal/reservations/{id}", order.id()))
                    .body(new ReservationRequest(order.sku(), order.quantity())).retrieve().body(Reservation.class);
            if (reservation == null || reservation.outcome() == null
                    || !order.id().equals(reservation.orderId()) || !order.sku().equals(reservation.sku())
                    || order.quantity() != reservation.quantity()) {
                throw new RestClientException("Invalid inventory response");
            }
            return reservation.outcome();
        });
    }

    PaymentOutcome pay(Order order, long amountPaise) {
        return call("payment", () -> {
            var result = client.put().uri(destination(payment, "/internal/payments/{id}", order.id()))
                    .body(new PaymentRequest(order.sku(), amountPaise)).retrieve().body(Payment.class);
            if (result == null || result.outcome() == null || !order.id().equals(result.orderId())
                    || !order.sku().equals(result.sku()) || amountPaise != result.amountPaise()) {
                throw new RestClientException("Invalid payment response");
            }
            return result.outcome();
        });
    }

    void release(UUID orderId) {
        putForOrder("inventory", inventory, "/internal/reservations/{id}/release", orderId);
    }

    void ship(UUID orderId) {
        putForOrder("shipping", shipping, "/internal/shipments/{id}", orderId);
    }

    void notifyShipment(UUID orderId) {
        putForOrder("notification", notification, "/internal/notifications/{id}", orderId);
    }

    private void putForOrder(String service, URI base, String path, UUID orderId) {
        call(service, () -> {
            var result = client.put().uri(destination(base, path, orderId)).retrieve().body(Acknowledgment.class);
            if (result == null || !orderId.equals(result.orderId())) {
                throw new RestClientException("Invalid acknowledgment");
            }
            return result;
        });
    }

    private URI destination(URI base, String path, Object key) {
        String serviceId = base.getHost();
        var instance = loadBalancer.choose(serviceId);
        if (instance == null) {
            throw new ResourceAccessException("No healthy registered instance for " + serviceId);
        }
        var logicalUri = UriComponentsBuilder.fromUri(base).path(path).buildAndExpand(key).toUri();
        return loadBalancer.reconstructURI(instance, logicalUri);
    }

    private <T> T call(String service, Supplier<T> operation) {
        // One bulkhead slot per logical call. The circuit breaker counts its final outcome.
        var retried = Retry.decorateSupplier(retry, operation);
        var guarded = CircuitBreaker.decorateSupplier(breakers.circuitBreaker(service), retried);
        try {
            return Bulkhead.decorateSupplier(bulkheads.bulkhead(service), guarded).get();
        } catch (RestClientException | CallNotPermittedException | BulkheadFullException error) {
            throw new Unavailable(service, error);
        }
    }

    static class Unavailable extends RuntimeException {
        Unavailable(String service, RuntimeException cause) {
            super(service, cause);
        }
    }

    enum InventoryOutcome { RESERVED, UNAVAILABLE }
    enum PaymentOutcome { APPROVED, DECLINED }

    private record Product(String sku, long pricePaise) {
    }

    private record ReservationRequest(String sku, int quantity) {
    }

    private record Reservation(UUID orderId, String sku, int quantity, InventoryOutcome outcome) {
    }

    private record PaymentRequest(String sku, long amountPaise) {
    }

    private record Payment(UUID orderId, String sku, long amountPaise, PaymentOutcome outcome) {
    }

    private record Acknowledgment(UUID orderId) {
    }
}

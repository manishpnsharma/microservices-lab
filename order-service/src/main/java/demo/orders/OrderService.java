package demo.orders;

import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class OrderService {
    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderRepository orders;
    private final DownstreamClients downstream;

    OrderService(OrderRepository orders, DownstreamClients downstream) {
        this.orders = orders;
        this.downstream = downstream;
    }

    PutResult put(UUID id, String sku, int quantity) {
        boolean created = orders.insertPending(id, sku, quantity);
        Order order = get(id);
        if (!order.sku().equals(sku) || order.quantity() != quantity) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Order ID already has a different request");
        }

        if (order.status() != Order.Status.PENDING) {
            return new PutResult(order, created);
        }

        // The PENDING row is committed before the network call starts.
        try {
            var price = orders.unitPrice(id);
            if (price.isEmpty()) {
                var quote = downstream.priceFor(sku);
                if (quote.isEmpty()) {
                    finish(id, Order.Status.REJECTED);
                    return new PutResult(get(id), created);
                }
                price = Optional.of(orders.snapshotPrice(id, quote.get()));
            }

            if (downstream.reserve(order) == DownstreamClients.InventoryOutcome.UNAVAILABLE) {
                finish(id, Order.Status.REJECTED);
            } else if (downstream.pay(order, Math.multiplyExact(price.get(), quantity))
                    == DownstreamClients.PaymentOutcome.DECLINED) {
                downstream.release(id);
                finish(id, Order.Status.REJECTED);
            } else {
                finish(id, Order.Status.CONFIRMED);
            }
        } catch (DownstreamClients.Unavailable failure) {
            log.warn("Order {} pending at {} ({})", id, failure.getMessage(),
                    failure.getCause().getClass().getSimpleName());
        }

        // A concurrent request may already have completed this order.
        return new PutResult(get(id), created);
    }

    private void finish(UUID id, Order.Status status) {
        if (orders.finish(id, status)) {
            log.info("Order {} is {}", id, status);
        }
    }

    Order get(UUID id) {
        return orders.find(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
    }

    record PutResult(Order order, boolean created) {
    }
}

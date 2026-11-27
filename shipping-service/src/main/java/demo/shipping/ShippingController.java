package demo.shipping;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class ShippingController {
    private static final Logger log = LoggerFactory.getLogger(ShippingController.class);
    private final JdbcClient jdbc;

    ShippingController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PutMapping("/internal/shipments/{orderId}")
    Shipment create(@PathVariable UUID orderId) {
        String reference = "SHIP-" + orderId;
        try {
            jdbc.sql("INSERT INTO shipments (order_id, tracking_reference) VALUES (:id, :reference)")
                    .param("id", orderId).param("reference", reference).update();
            log.info("Created shipment for order {}", orderId);
            return new Shipment(orderId, reference);
        } catch (DuplicateKeyException duplicate) {
            return get(orderId);
        }
    }

    @GetMapping("/internal/shipments/{orderId}")
    Shipment get(@PathVariable UUID orderId) {
        return jdbc.sql("SELECT tracking_reference FROM shipments WHERE order_id = :id")
                .param("id", orderId).query(String.class).optional()
                .map(reference -> new Shipment(orderId, reference))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Shipment not found"));
    }

    record Shipment(UUID orderId, String trackingReference) {
    }
}

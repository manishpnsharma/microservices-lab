package demo.notification;

import java.time.OffsetDateTime;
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
class NotificationController {
    private static final Logger log = LoggerFactory.getLogger(NotificationController.class);
    private final JdbcClient jdbc;

    NotificationController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @PutMapping("/internal/notifications/{orderId}")
    Notification create(@PathVariable UUID orderId) {
        try {
            jdbc.sql("INSERT INTO notifications (order_id) VALUES (:id)")
                    .param("id", orderId).update();
            log.info("Recorded simulated shipment notification for order {}", orderId);
        } catch (DuplicateKeyException duplicate) {
            // The existing receipt is returned below.
        }
        return get(orderId);
    }

    @GetMapping("/internal/notifications/{orderId}")
    Notification get(@PathVariable UUID orderId) {
        return jdbc.sql("SELECT created_at FROM notifications WHERE order_id = :id")
                .param("id", orderId).query(OffsetDateTime.class).optional()
                .map(createdAt -> new Notification(orderId, createdAt))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification not found"));
    }

    record Notification(UUID orderId, OffsetDateTime createdAt) {
    }
}

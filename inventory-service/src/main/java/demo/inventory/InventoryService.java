package demo.inventory;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@Service
class InventoryService {
    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;

    InventoryService(JdbcClient jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    Stock stock(String sku) {
        return jdbc.sql("SELECT available FROM stock WHERE sku = :sku")
                .param("sku", sku)
                .query(Integer.class)
                .optional()
                .map(available -> new Stock(sku, available))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "SKU not found"));
    }

    ReservationResult reserve(UUID orderId, String sku, int quantity) {
        try {
            var reservation = transactions.execute(status -> createReservation(orderId, sku, quantity));
            log.info("Reservation {} for order {}", reservation.outcome(), orderId);
            return new ReservationResult(reservation, true);
        } catch (DuplicateKeyException duplicate) {
            // The losing transaction has rolled back. Read the committed decision.
            var existing = jdbc.sql("""
                    SELECT sku, quantity, outcome FROM reservations WHERE order_id = :id
                    """)
                    .param("id", orderId)
                    .query((row, index) -> new Reservation(orderId, row.getString("sku"),
                            row.getInt("quantity"), Outcome.valueOf(row.getString("outcome"))))
                    .single();
            if (!existing.sku().equals(sku) || existing.quantity() != quantity) {
                throw new ResponseStatusException(HttpStatus.CONFLICT,
                        "Order ID already has a different reservation request");
            }
            return new ReservationResult(existing, false);
        }
    }

    private Reservation createReservation(UUID orderId, String sku, int quantity) {
        // Claim the order ID before changing stock, within the same transaction.
        jdbc.sql("""
                INSERT INTO reservations (order_id, sku, quantity) VALUES (:id, :sku, :quantity)
                """)
                .param("id", orderId).param("sku", sku).param("quantity", quantity)
                .update();

        int updated = jdbc.sql("""
                UPDATE stock SET available = available - :quantity
                WHERE sku = :sku AND available >= :quantity
                """)
                .param("sku", sku).param("quantity", quantity)
                .update();

        Outcome outcome = updated == 1 ? Outcome.RESERVED : Outcome.UNAVAILABLE;
        jdbc.sql("UPDATE reservations SET outcome = :outcome WHERE order_id = :id")
                .param("outcome", outcome.name()).param("id", orderId)
                .update();

        return new Reservation(orderId, sku, quantity, outcome);
    }

    Release release(UUID orderId) {
        return transactions.execute(status -> {
            // Only the first compensation changes stock, even when calls overlap.
            var reservation = jdbc.sql("""
                    SELECT sku, quantity, released FROM reservations
                    WHERE order_id = :id AND outcome = 'RESERVED' FOR UPDATE
                    """)
                    .param("id", orderId)
                    .query((row, index) -> new HeldStock(row.getString("sku"),
                            row.getInt("quantity"), row.getBoolean("released")))
                    .optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Reservation not found"));

            if (!reservation.released()) {
                jdbc.sql("UPDATE stock SET available = available + :quantity WHERE sku = :sku")
                        .param("quantity", reservation.quantity()).param("sku", reservation.sku()).update();
                jdbc.sql("UPDATE reservations SET released = TRUE WHERE order_id = :id")
                        .param("id", orderId).update();
                log.info("Released stock for order {}", orderId);
            }
            return new Release(orderId);
        });
    }

    private record HeldStock(String sku, int quantity, boolean released) {
    }

    record Release(UUID orderId) {
    }

    enum Outcome { RESERVED, UNAVAILABLE }

    record Stock(String sku, int available) {
    }

    record Reservation(UUID orderId, String sku, int quantity, Outcome outcome) {
    }

    record ReservationResult(Reservation reservation, boolean created) {
    }
}

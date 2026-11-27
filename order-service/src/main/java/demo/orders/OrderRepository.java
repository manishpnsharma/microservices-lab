package demo.orders;

import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class OrderRepository {
    private final JdbcClient jdbc;
    private final OutboxRepository outbox;

    OrderRepository(JdbcClient jdbc, OutboxRepository outbox) {
        this.jdbc = jdbc;
        this.outbox = outbox;
    }

    boolean insertPending(UUID id, String sku, int quantity) {
        try {
            jdbc.sql("""
                    INSERT INTO purchase_orders (id, sku, quantity, order_status)
                    VALUES (:id, :sku, :quantity, 'PENDING')
                    """)
                    .param("id", id).param("sku", sku).param("quantity", quantity)
                    .update();
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }

    Optional<Order> find(UUID id) {
        return jdbc.sql("SELECT sku, quantity, order_status FROM purchase_orders WHERE id = :id")
                .param("id", id)
                .query((row, index) -> new Order(id, row.getString("sku"),
                        row.getInt("quantity"), Order.Status.valueOf(row.getString("order_status"))))
                .optional();
    }

    Optional<Long> unitPrice(UUID id) {
        // Map nullable rows through Optional; no price has been accepted yet.
        return jdbc.sql("SELECT unit_price_paise FROM purchase_orders WHERE id = :id AND unit_price_paise IS NOT NULL")
                .param("id", id).query(Long.class).optional();
    }

    long snapshotPrice(UUID id, long price) {
        jdbc.sql("""
                UPDATE purchase_orders SET unit_price_paise = :price
                WHERE id = :id AND unit_price_paise IS NULL
                """).param("price", price).param("id", id).update();
        return unitPrice(id).orElseThrow();
    }

    @Transactional
    boolean finish(UUID id, Order.Status status) {
        int changed = jdbc.sql("""
                UPDATE purchase_orders SET order_status = :status
                WHERE id = :id AND order_status = 'PENDING'
                """)
                .param("id", id).param("status", status.name())
                .update();
        if (changed == 1 && status == Order.Status.CONFIRMED) {
            outbox.enqueue(id);
        }
        return changed == 1;
    }
}

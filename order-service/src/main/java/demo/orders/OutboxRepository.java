package demo.orders;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
class OutboxRepository {
    private final JdbcClient jdbc;

    OutboxRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void enqueue(UUID orderId) {
        jdbc.sql("INSERT INTO order_outbox (order_id, stage) VALUES (:id, 'SHIP')")
                .param("id", orderId).update();
    }

    List<Entry> due() {
        return jdbc.sql("""
                SELECT order_id, stage, attempts FROM order_outbox
                WHERE stage <> 'DONE' AND next_attempt_at <= CURRENT_TIMESTAMP
                ORDER BY next_attempt_at, order_id LIMIT 20
                """).query((row, index) -> new Entry(row.getObject("order_id", UUID.class),
                        Stage.valueOf(row.getString("stage")), row.getInt("attempts"))).list();
    }

    void advance(Entry entry, Stage next) {
        jdbc.sql("""
                UPDATE order_outbox SET stage = :next, attempts = 0, next_attempt_at = CURRENT_TIMESTAMP
                WHERE order_id = :id AND stage = :stage
                """).param("id", entry.orderId()).param("stage", entry.stage().name())
                .param("next", next.name()).update();
    }

    void defer(Entry entry) {
        long backoffSeconds = 1L << Math.min(entry.attempts(), 5);
        jdbc.sql("""
                UPDATE order_outbox SET attempts = attempts + 1, next_attempt_at = :next
                WHERE order_id = :id AND stage = :stage
                """).param("id", entry.orderId()).param("stage", entry.stage().name())
                .param("next", OffsetDateTime.now().plusSeconds(backoffSeconds)).update();
    }

    record Entry(UUID orderId, Stage stage, int attempts) {
    }

    enum Stage { SHIP, NOTIFY, DONE }
}

package demo.payment;

import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class PaymentController {
    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);
    private final JdbcClient jdbc;
    private final String declineSku;

    PaymentController(JdbcClient jdbc, @Value("${payment.decline-sku}") String declineSku) {
        this.jdbc = jdbc;
        this.declineSku = declineSku;
    }

    @PutMapping("/internal/payments/{orderId}")
    Payment pay(@PathVariable UUID orderId, @Valid @RequestBody PaymentRequest request) {
        var outcome = request.sku().equals(declineSku) ? Outcome.DECLINED : Outcome.APPROVED;
        try {
            jdbc.sql("""
                    INSERT INTO payments (order_id, sku, amount_paise, outcome)
                    VALUES (:id, :sku, :amount, :outcome)
                    """)
                    .param("id", orderId).param("sku", request.sku())
                    .param("amount", request.amountPaise()).param("outcome", outcome.name()).update();
            log.info("Payment {} for order {}", outcome, orderId);
            return new Payment(orderId, request.sku(), request.amountPaise(), outcome);
        } catch (DuplicateKeyException duplicate) {
            Payment saved = get(orderId);
            if (!saved.sku().equals(request.sku()) || saved.amountPaise() != request.amountPaise()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "Payment inputs already recorded");
            }
            return saved;
        }
    }

    @GetMapping("/internal/payments/{orderId}")
    Payment get(@PathVariable UUID orderId) {
        return jdbc.sql("SELECT sku, amount_paise, outcome FROM payments WHERE order_id = :id")
                .param("id", orderId)
                .query((row, index) -> new Payment(orderId, row.getString("sku"), row.getLong("amount_paise"),
                        Outcome.valueOf(row.getString("outcome"))))
                .optional()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Payment not found"));
    }

    enum Outcome { APPROVED, DECLINED }

    record Payment(UUID orderId, String sku, long amountPaise, Outcome outcome) {
    }

    record PaymentRequest(@NotNull @Pattern(regexp = "[A-Z0-9][A-Z0-9-]{0,31}") String sku,
                          @NotNull @Positive Long amountPaise) {
    }
}

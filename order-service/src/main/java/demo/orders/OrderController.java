package demo.orders;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/orders")
class OrderController {
    private final OrderService orders;

    OrderController(OrderService orders) {
        this.orders = orders;
    }

    @PutMapping("/{id}")
    ResponseEntity<Order> put(@PathVariable UUID id, @Valid @RequestBody OrderRequest request) {
        var result = orders.put(id, request.sku(), request.quantity());
        URI location = URI.create("/orders/" + id);
        if (result.order().status() == Order.Status.PENDING) {
            return ResponseEntity.status(HttpStatus.ACCEPTED).location(location).body(result.order());
        }
        if (result.created()) {
            return ResponseEntity.created(location).body(result.order());
        }
        return ResponseEntity.ok(result.order());
    }

    @GetMapping("/{id}")
    Order get(@PathVariable UUID id) {
        return orders.get(id);
    }

    record OrderRequest(
            @NotNull @Pattern(regexp = "[A-Z0-9][A-Z0-9-]{0,31}") String sku,
            @NotNull @Positive Integer quantity) {
    }
}

package demo.inventory;

import java.net.URI;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class InventoryController {
    private final InventoryService inventory;

    InventoryController(InventoryService inventory) {
        this.inventory = inventory;
    }

    @GetMapping("/stock/{sku}")
    InventoryService.Stock stock(@PathVariable String sku) {
        return inventory.stock(sku);
    }

    @PutMapping("/internal/reservations/{orderId}")
    ResponseEntity<InventoryService.Reservation> reserve(
            @PathVariable UUID orderId, @Valid @RequestBody ReservationRequest request) {
        var result = inventory.reserve(orderId, request.sku(), request.quantity());
        if (result.created()) {
            return ResponseEntity.created(URI.create("/internal/reservations/" + orderId))
                    .body(result.reservation());
        }
        return ResponseEntity.ok(result.reservation());
    }

    @PutMapping("/internal/reservations/{orderId}/release")
    InventoryService.Release release(@PathVariable UUID orderId) {
        return inventory.release(orderId);
    }

    record ReservationRequest(
            @NotNull @Pattern(regexp = "[A-Z0-9][A-Z0-9-]{0,31}") String sku,
            @NotNull @Positive Integer quantity) {
    }
}

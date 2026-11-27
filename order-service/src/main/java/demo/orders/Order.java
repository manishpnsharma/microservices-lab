package demo.orders;

import java.util.UUID;

record Order(UUID id, String sku, int quantity, Status status) {
    enum Status { PENDING, CONFIRMED, REJECTED }
}

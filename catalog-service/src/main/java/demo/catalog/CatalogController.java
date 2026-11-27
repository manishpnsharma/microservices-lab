package demo.catalog;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class CatalogController {
    private static final Logger log = LoggerFactory.getLogger(CatalogController.class);
    private final long pricePaise;
    private final String instance;

    CatalogController(@Value("${catalog.book-price-paise}") long pricePaise,
                      @Value("${server.port}") String instance) {
        this.pricePaise = pricePaise;
        this.instance = instance;
    }

    @GetMapping("/products/{sku}")
    Product product(@PathVariable String sku) {
        String name = switch (sku) {
            case "BOOK-101" -> "Microservices Handbook";
            case "BOOK-DECLINE" -> "Payment Decline Example";
            default -> throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Unknown SKU");
        };
        log.info("Looked up product {} on instance {}", sku, instance);
        return new Product(sku, name, pricePaise, instance);
    }

    record Product(String sku, String name, long pricePaise, String instance) {
    }
}

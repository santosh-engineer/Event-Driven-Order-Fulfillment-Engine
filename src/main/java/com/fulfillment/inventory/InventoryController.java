package com.fulfillment.inventory;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final InventoryRepository inventoryRepository;

    public InventoryController(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    @GetMapping
    public List<InventoryItemResponse> list() {
        return inventoryRepository.findAll().stream()
            .map(i -> new InventoryItemResponse(
                i.sku(), i.name(), i.unitPricePaise(), i.onHand(), i.reserved(), i.available(), i.updatedAt()
            ))
            .toList();
    }

    public record InventoryItemResponse(
        String sku,
        String name,
        long unitPricePaise,
        int onHand,
        int reserved,
        int available,
        java.time.Instant updatedAt
    ) {}
}

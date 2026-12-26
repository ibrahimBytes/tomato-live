package dev.tomato.orders;

import com.fasterxml.jackson.databind.JsonNode;
import dev.tomato.auth.Actor;
import dev.tomato.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    private final OrderService service;
    public OrderController(OrderService service) { this.service = service; }

    @PostMapping
    public ResponseEntity<OrderRecord> create(@RequestHeader(value="Idempotency-Key", required=false) String key,
                                               @RequestBody JsonNode json) {
        Actor actor = Actor.current();
        JsonNode claimedCustomer = OrderInput.first(json, "customer_id", "customerId");
        if (claimedCustomer != null && !OrderInput.uuid(claimedCustomer, "customer_id").equals(actor.id()))
            throw ApiException.forbidden("Customer identity does not match token");
        OrderService.Created result = service.create(actor, key, OrderInput.parse(json));
        return ResponseEntity.status(result.newlyCreated() ? HttpStatus.CREATED : HttpStatus.OK).body(result.order());
    }

    @PostMapping("/{id}/status")
    public OrderRecord status(@PathVariable UUID id, @RequestBody JsonNode json) {
        JsonNode status = OrderInput.first(json, "status");
        if (status == null || !status.isTextual()) throw ApiException.badRequest("status is required");
        return service.changeStatus(Actor.current(), id, status.textValue());
    }

    @GetMapping("/{id}")
    public OrderRecord get(@PathVariable UUID id) { return service.get(Actor.current(), id); }
}

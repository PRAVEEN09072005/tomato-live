package com.tomatolive.orders;

import com.tomatolive.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.UUID;

/** M2 — order creation, retrieval and state transitions. */
@RestController
@RequestMapping("/api/orders")
@Tag(name = "Orders", description = "Idempotent order creation, state machine and order JSON")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    @Operation(summary = "Place an order (Idempotency-Key required)",
            description = "Replaying the same Idempotency-Key for the same customer returns the original order; "
                    + "the response header Idempotency-Replayed is true on a replay.")
    public ResponseEntity<OrderResponse> create(
            @Parameter(description = "Customer-scoped idempotency key (max 255 chars)", required = true)
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        OrderService.CreateResult result = orderService.create(SecurityUtils.require(), idempotencyKey, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/api/orders/" + result.order().id()))
                .header("Idempotency-Replayed", Boolean.toString(result.replayed()))
                .body(result.order());
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an order by id")
    public OrderResponse get(@PathVariable UUID id) {
        return orderService.get(id, SecurityUtils.require());
    }

    @PostMapping("/{id}/status")
    @Operation(summary = "Transition an order through the state machine",
            description = "PLACED → ACCEPTED (requires verified payment.succeeded) → READY → PICKED_UP → DELIVERED. "
                    + "PLACED/ACCEPTED/READY may be safely CANCELLED. Invalid transitions return 409.")
    public OrderResponse changeStatus(@PathVariable UUID id, @Valid @RequestBody UpdateStatusRequest request) {
        return orderService.changeStatus(id, SecurityUtils.require(), request.status());
    }
}

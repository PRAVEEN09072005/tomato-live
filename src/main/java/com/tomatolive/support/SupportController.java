package com.tomatolive.support;

import com.tomatolive.common.SecurityUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** M7 — grounded order/delay support endpoint. */
@RestController
@RequestMapping("/api/support")
@Tag(name = "Support", description = "Deterministic, tool-grounded order delay support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    @Operation(summary = "Ask about an order or a delay",
            description = "Answers strictly from order/dispatch/offer database rows, Redis rider availability and "
                    + "Haversine ETA calculations. Returns delay_reason ∈ {NONE, PAYMENT_PENDING, "
                    + "KITCHEN_PREP_DELAY, NO_RIDER_AVAILABLE, DISPATCH_TIMEOUT, TRAFFIC_OR_TRANSIT_DELAY}. "
                    + "The order UUID may be supplied as order_id or embedded in the question.")
    public SupportResponse ask(@Valid @RequestBody SupportRequest request) {
        return supportService.ask(request, SecurityUtils.require());
    }
}

package com.tomatolive.rider;

import com.tomatolive.common.SecurityUtils;
import com.tomatolive.dispatch.OfferService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** M3/M4 — rider presence pings and dispatch offer actions. */
@RestController
@RequestMapping("/api/riders")
@Tag(name = "Riders", description = "Location pings, dispatch offers, accept and reject")
public class RiderController {

    private final RiderLocationService locationService;
    private final OfferService offerService;

    public RiderController(RiderLocationService locationService, OfferService offerService) {
        this.locationService = locationService;
        this.offerService = offerService;
    }

    @PostMapping("/{id}/location")
    @Operation(summary = "Ingest a rider GPS ping",
            description = "Updates Redis GEO riders:geo and the 60s TTL key rider:online:<id>, persists "
                    + "the latest position on the rider row and pushes rider_location SSE frames to active orders. "
                    + "Send roughly every 5 seconds while online.")
    public RiderLocationResponse location(@PathVariable UUID id, @Valid @RequestBody RiderLocationRequest request) {
        return locationService.updateLocation(id, SecurityUtils.require(), request);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get rider workload, capacity and latest location state")
    public RiderLocationService.RiderState rider(@PathVariable UUID id) {
        return locationService.getRider(id, SecurityUtils.require());
    }

    @GetMapping("/{id}/offers")
    @Operation(summary = "List active pending dispatch offers for a rider",
            description = "Returns only PENDING, unexpired offers for READY unassigned orders.")
    public OffersResponse offers(@PathVariable UUID id) {
        return offerService.listOffers(id, SecurityUtils.require());
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @Operation(summary = "Accept a dispatch offer",
            description = "Pessimistic locks + atomic conditional updates guarantee one winner and no capacity "
                    + "overflow. Late accepts after expires_at return 409 OFFER_EXPIRED and mark the offer EXPIRED. "
                    + "A rider at capacity receives 409 RIDER_CAPACITY_FULL and the order is re-offered to the next rider.")
    public AcceptResponse accept(@PathVariable UUID id, @PathVariable UUID offerId) {
        return offerService.accept(id, offerId, SecurityUtils.require());
    }

    @PostMapping("/{id}/offers/{offerId}/reject")
    @Operation(summary = "Reject a dispatch offer",
            description = "Marks the offer REJECTED and asynchronously re-offers the order to the next nearest eligible rider.")
    public RejectResponse reject(@PathVariable UUID id, @PathVariable UUID offerId) {
        return offerService.reject(id, offerId, SecurityUtils.require());
    }
}

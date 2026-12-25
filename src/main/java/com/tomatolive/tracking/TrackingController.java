package com.tomatolive.tracking;

import com.tomatolive.common.SecurityUtils;
import com.tomatolive.orders.OrderService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

/** M5 — Server-Sent Events tracking stream. */
@RestController
@RequestMapping("/api/orders")
@Tag(name = "Tracking", description = "Live order status and rider location over SSE")
public class TrackingController {

    private final OrderService orderService;
    private final TrackingService trackingService;

    public TrackingController(OrderService orderService, TrackingService trackingService) {
        this.orderService = orderService;
        this.trackingService = trackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Stream live order status, rider location pings and dynamic Haversine ETA (SSE)",
            description = "Connect with Authorization: Bearer <jwt>, or use ?token=<jwt> for browser EventSource. "
                    + "Frames are unnamed SSE data events with JSON: type=snapshot|order_status|rider_location|ping. "
                    + "rider_location frames include lat, lng, distance_km, eta_seconds and eta_minutes.")
    public SseEmitter track(@PathVariable UUID id) {
        // Authorise and verify existence before opening the long-lived stream.
        orderService.get(id, SecurityUtils.require());
        return trackingService.subscribe(id);
    }
}

package com.tomatolive.tracking;

import com.tomatolive.common.Haversine;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.orders.OrderStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;

/**
 * Computes a dynamic ETA from the rider's latest coordinates to the order drop-off using the
 * Haversine great-circle distance and the configured average rider speed.
 */
@Component
public class EtaCalculator {

    private final TomatoProperties properties;

    public EtaCalculator(TomatoProperties properties) {
        this.properties = properties;
    }

    /**
     * @param order   current order row
     * @param riderId rider currently assigned, or {@code null}
     * @param lat     latest rider latitude, or {@code null} when no ping has been received
     * @param lng     latest rider longitude, or {@code null}
     */
    public EtaResult calculate(OrderRow order, UUID riderId, Double lat, Double lng) {
        Instant now = Instant.now();
        if (order.status() == OrderStatus.DELIVERED) {
            return new EtaResult(true, riderId, lat, lng, 0.0, 0L, 0L,
                    "delivered", now);
        }
        if (order.status() == OrderStatus.CANCELLED) {
            return unavailable(riderId, lat, lng, "cancelled", now);
        }
        if (lat == null || lng == null || !Double.isFinite(lat) || !Double.isFinite(lng)) {
            return unavailable(riderId, lat, lng, "rider_location_unavailable", now);
        }
        double distanceKm = Haversine.distanceKm(lat, lng, order.deliveryLat(), order.deliveryLng());
        long etaSeconds = Haversine.travelSeconds(distanceKm, properties.getTracking().getRiderSpeedKmh());
        long etaMinutes = etaSeconds == 0 ? 0 : (etaSeconds + 59) / 60;
        return new EtaResult(true, riderId, lat, lng, Haversine.round2(distanceKm),
                etaSeconds, etaMinutes, "haversine_rider_to_dropoff", now);
    }

    private static EtaResult unavailable(UUID riderId, Double lat, Double lng, String source, Instant now) {
        return new EtaResult(false, riderId, lat, lng, null, null, null, source, now);
    }

    /** Serialisable ETA projection included in SSE frames and support answers. */
    public record EtaResult(
            boolean available,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Double distanceKm,
            Long etaSeconds,
            Long etaMinutes,
            String source,
            Instant computedAt
    ) {
    }
}

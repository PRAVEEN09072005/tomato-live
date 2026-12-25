package com.tomatolive.support;

import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.rider.RiderLocationService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tool 2 for M7 support: live rider availability via Redis GEOSEARCH/TTL presence, plus the
 * assigned rider's persisted location and workload from PostgreSQL.
 */
@Component
public class RiderAvailabilityTool {

    private final JdbcTemplate jdbc;
    private final RiderLocationService locationService;
    private final TomatoProperties properties;

    public RiderAvailabilityTool(JdbcTemplate jdbc, RiderLocationService locationService,
                                 TomatoProperties properties) {
        this.jdbc = jdbc;
        this.locationService = locationService;
        this.properties = properties;
    }

    public Availability inspect(OrderRow order, OrderLookupTool.RestaurantInfo restaurant, Instant now) {
        double radiusKm = properties.getDispatch().getRadiusKm();
        List<RiderLocationService.RiderCandidate> candidates = locationService.findNearestOnlineRiders(
                restaurant.lat(), restaurant.lng(), radiusKm, 500);

        int eligible = 0;
        List<UUID> eligibleRiderIds = new ArrayList<>();
        for (RiderLocationService.RiderCandidate candidate : candidates) {
            List<Workload> workloads = jdbc.query(
                    "SELECT capacity, active_orders, is_active FROM riders WHERE user_id = ?",
                    (rs, rowNum) -> new Workload(rs.getInt("capacity"), rs.getInt("active_orders"),
                            rs.getBoolean("is_active")),
                    candidate.riderId());
            if (workloads.isEmpty()) {
                continue;
            }
            Workload workload = workloads.getFirst();
            if (workload.active() && workload.activeOrders() < workload.capacity()) {
                eligible++;
                eligibleRiderIds.add(candidate.riderId());
            }
        }

        boolean riderOnline = false;
        Double riderLat = null;
        Double riderLng = null;
        Long locationAgeSeconds = null;
        if (order.riderId() != null) {
            riderOnline = locationService.isOnline(order.riderId());
            List<AssignedLocation> rows = jdbc.query("""
                            SELECT current_lat, current_lng, last_location_at
                              FROM riders WHERE user_id = ?
                            """,
                    (rs, rowNum) -> {
                        Double lat = rs.getObject("current_lat") == null ? null : rs.getDouble("current_lat");
                        Double lng = rs.getObject("current_lng") == null ? null : rs.getDouble("current_lng");
                        OffsetDateTime last = rs.getObject("last_location_at", OffsetDateTime.class);
                        return new AssignedLocation(lat, lng, last == null ? null : last.toInstant());
                    },
                    order.riderId());
            if (!rows.isEmpty()) {
                AssignedLocation location = rows.getFirst();
                riderLat = location.lat();
                riderLng = location.lng();
                if (location.lastLocationAt() != null) {
                    locationAgeSeconds = Math.max(0L, Duration.between(location.lastLocationAt(), now).toSeconds());
                }
            }
        }

        return new Availability(riderOnline, riderLat, riderLng, locationAgeSeconds,
                candidates.size(), eligible, List.copyOf(eligibleRiderIds), radiusKm);
    }

    public record Availability(
            boolean assignedRiderOnline,
            Double assignedRiderLat,
            Double assignedRiderLng,
            Long assignedRiderLocationAgeSeconds,
            int onlineRidersWithinRadius,
            int eligibleRidersWithinRadius,
            List<UUID> eligibleRiderIds,
            double radiusKm
    ) {
    }

    private record Workload(int capacity, int activeOrders, boolean active) {
    }

    private record AssignedLocation(Double lat, Double lng, Instant lastLocationAt) {
    }
}

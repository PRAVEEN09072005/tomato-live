package com.tomatolive.rider;

import com.tomatolive.common.ApiException;
import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.DbTime;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.common.Haversine;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.tracking.TrackingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * M3 — rider location ingestion and live presence.
 *
 * <p>Every ping updates the durable rider row, adds the rider to Redis GEO key
 * {@code riders:geo}, refreshes {@code rider:online:<id>} with a 60 second TTL and fans the
 * position out to active SSE subscribers. Dispatch only selects candidates whose online key
 * still exists, so a rider who stops pinging disappears after the TTL even though GEOSET keeps
 * historical members.</p>
 */
@Service
public class RiderLocationService {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);
    private static final long LOG_THROTTLE_MS = 10_000L;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final TomatoProperties properties;
    private final TrackingService trackingService;
    private final AtomicLong lastRedisLog = new AtomicLong(0L);

    public RiderLocationService(JdbcTemplate jdbc, StringRedisTemplate redis,
                                TomatoProperties properties, TrackingService trackingService) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.properties = properties;
        this.trackingService = trackingService;
    }

    /** Records a GPS ping and refreshes Redis GEO + presence TTL. */
    public RiderLocationResponse updateLocation(UUID riderId, CurrentUser actor, RiderLocationRequest request) {
        authorizeRider(riderId, actor);
        double lat = request.lat();
        double lng = request.lng();
        if (!Double.isFinite(lat) || !Double.isFinite(lng)) {
            throw ApiException.badRequest(ErrorCode.VALIDATION_ERROR, "lat and lng must be finite numbers", null);
        }

        RiderState rider = findRider(riderId)
                .orElseThrow(() -> ApiException.notFound(ErrorCode.RIDER_NOT_FOUND, "Rider not found"));
        if (!rider.active()) {
            throw ApiException.conflict(ErrorCode.DATA_CONFLICT, "Rider is inactive", null);
        }

        Instant now = Instant.now();
        jdbc.update("""
                UPDATE riders
                   SET current_lat = ?, current_lng = ?, last_location_at = ?, updated_at = ?
                 WHERE user_id = ?
                """, lat, lng, DbTime.ts(now), DbTime.ts(now), riderId);

        boolean redisOnline = false;
        String onlineKey = onlineKey(riderId);
        try {
            GeoOperations<String, String> geo = redis.opsForGeo();
            // Redis GEO coordinates are (longitude, latitude).
            geo.add(properties.getRider().getGeoKey(), new Point(lng, lat), riderId.toString());
            redis.opsForValue().set(onlineKey, now.toString(),
                    Duration.ofSeconds(properties.getRider().getOnlineTtlSeconds()));
            redisOnline = true;
        } catch (DataAccessException ex) {
            noteRedisFailure("location update", ex);
        }

        // Location pings are only useful while an assigned order is READY/PICKED_UP.
        trackingService.publishRiderLocation(riderId, lat, lng, now);

        return new RiderLocationResponse(riderId, lat, lng, redisOnline,
                properties.getRider().getOnlineTtlSeconds(),
                properties.getRider().getLocationPingSeconds(),
                rider.activeOrders(), rider.capacity(), now);
    }

    /**
     * Returns online riders within {@code radiusKm} of the pickup point, nearest first.
     * GEOSEARCH does the radius/ordering work; the 60 second TTL keys then filter out expired
     * riders. If Redis itself is unreachable, a database-backed last-seen fallback keeps
     * dispatch available with the same TTL semantics.
     */
    public List<RiderCandidate> findNearestOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        int safeLimit = Math.max(1, Math.min(limit, 500));
        try {
            GeoOperations<String, String> geo = redis.opsForGeo();
            Circle circle = new Circle(new Point(lng, lat), new Distance(radiusKm, Metrics.KILOMETERS));
            RedisGeoCommands.GeoSearchCommandArgs args = RedisGeoCommands.GeoSearchCommandArgs
                    .newGeoSearchArgs()
                    .includeCoordinates()
                    .includeDistance()
                    .sortAscending()
                    .limit(safeLimit);
            GeoResults<RedisGeoCommands.GeoLocation<String>> results;
            try {
                // Preferred modern command (Redis 6.2+): GEOSEARCH FROMLONLAT ... BYRADIUS.
                GeoReference<String> center = GeoReference.fromCoordinate(lng, lat);
                results = geo.search(properties.getRider().getGeoKey(), center,
                        new Distance(radiusKm, Metrics.KILOMETERS), args);
            } catch (DataAccessException unsupportedOrFailed) {
                // Legacy Redis (<6.2, including the embedded Windows test binary) only supports
                // GEORADIUS. Same semantics; Redis being fully down still falls through below.
                RedisGeoCommands.GeoRadiusCommandArgs radiusArgs = RedisGeoCommands.GeoRadiusCommandArgs
                        .newGeoRadiusArgs()
                        .includeCoordinates()
                        .includeDistance()
                        .sortAscending()
                        .limit(safeLimit);
                results = geo.radius(properties.getRider().getGeoKey(), circle, radiusArgs);
            }
            if (results == null) {
                return List.of();
            }

            List<RawCandidate> raw = new ArrayList<>();
            for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : results.getContent()) {
                RedisGeoCommands.GeoLocation<String> location = result.getContent();
                UUID riderId = parseUuid(location.getName());
                if (riderId == null) {
                    continue;
                }
                Point point = location.getPoint();
                double candidateLat = point == null ? Double.NaN : point.getY();
                double candidateLng = point == null ? Double.NaN : point.getX();
                double distanceKm = result.getDistance() == null
                        ? Double.NaN : result.getDistance().getValue();
                raw.add(new RawCandidate(riderId, candidateLat, candidateLng, distanceKm));
            }
            if (raw.isEmpty()) {
                return List.of();
            }

            // Presence TTL check in one MGET: expired online keys are absent (null).
            List<String> keys = raw.stream().map(c -> onlineKey(c.riderId())).toList();
            List<String> presence = redis.opsForValue().multiGet(keys);
            List<RiderCandidate> online = new ArrayList<>();
            for (int i = 0; i < raw.size(); i++) {
                if (presence == null || i >= presence.size() || presence.get(i) == null) {
                    continue;
                }
                RawCandidate candidate = raw.get(i);
                double cLat = candidate.lat();
                double cLng = candidate.lng();
                if (!Double.isFinite(cLat) || !Double.isFinite(cLng)) {
                    List<RiderCandidate> fallbackCoords = coordinatesFromDb(candidate.riderId());
                    if (fallbackCoords.isEmpty()) {
                        continue;
                    }
                    cLat = fallbackCoords.getFirst().lat();
                    cLng = fallbackCoords.getFirst().lng();
                }
                double distance = Double.isFinite(candidate.distanceKm())
                        ? candidate.distanceKm() : Haversine.distanceKm(lat, lng, cLat, cLng);
                online.add(new RiderCandidate(candidate.riderId(), cLat, cLng, Haversine.round2(distance)));
            }
            return online;
        } catch (DataAccessException ex) {
            noteRedisFailure("geo search", ex);
            return fallbackSearchFromDatabase(lat, lng, radiusKm, safeLimit);
        }
    }

    public boolean isOnline(UUID riderId) {
        try {
            return Boolean.TRUE.equals(redis.hasKey(onlineKey(riderId)));
        } catch (DataAccessException ex) {
            noteRedisFailure("presence check", ex);
            return false;
        }
    }

    public RiderState getRider(UUID riderId, CurrentUser actor) {
        authorizeRider(riderId, actor);
        return findRider(riderId)
                .orElseThrow(() -> ApiException.notFound(ErrorCode.RIDER_NOT_FOUND, "Rider not found"));
    }

    public java.util.Optional<RiderState> findRider(UUID riderId) {
        return jdbc.query("""
                        SELECT user_id, capacity, active_orders, vehicle_type, current_lat, current_lng,
                               last_location_at, is_active
                          FROM riders WHERE user_id = ?
                        """,
                (rs, rowNum) -> {
                    OffsetDateTime last = rs.getObject("last_location_at", OffsetDateTime.class);
                    Double lat = rs.getObject("current_lat") == null ? null : rs.getDouble("current_lat");
                    Double lng = rs.getObject("current_lng") == null ? null : rs.getDouble("current_lng");
                    return new RiderState(
                            rs.getObject("user_id", UUID.class),
                            rs.getInt("capacity"), rs.getInt("active_orders"), rs.getString("vehicle_type"),
                            lat, lng, last == null ? null : last.toInstant(), rs.getBoolean("is_active"));
                }, riderId).stream().findFirst();
    }

    public static void authorizeRider(UUID riderId, CurrentUser actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.isRider() && actor.id().equals(riderId)) {
            return;
        }
        throw ApiException.forbidden("Rider " + riderId + " can only be accessed by that rider or an admin");
    }

    public String onlineKey(UUID riderId) {
        return properties.getRider().getOnlineKeyPrefix() + riderId;
    }

    private List<RiderCandidate> fallbackSearchFromDatabase(double lat, double lng, double radiusKm, int limit) {
        List<RiderCandidate> candidates = jdbc.query("""
                SELECT user_id, current_lat, current_lng
                  FROM riders
                 WHERE is_active = TRUE
                   AND current_lat IS NOT NULL AND current_lng IS NOT NULL
                   AND last_location_at IS NOT NULL
                   AND last_location_at > now() - make_interval(secs => CAST(? AS double precision))
                """,
                (rs, rowNum) -> {
                    UUID id = rs.getObject("user_id", UUID.class);
                    double cLat = rs.getDouble("current_lat");
                    double cLng = rs.getDouble("current_lng");
                    return new RiderCandidate(id, cLat, cLng, Haversine.round2(Haversine.distanceKm(lat, lng, cLat, cLng)));
                }, properties.getRider().getOnlineTtlSeconds());
        return candidates.stream()
                .filter(c -> c.distanceKm() <= radiusKm)
                .sorted(Comparator.comparingDouble(RiderCandidate::distanceKm))
                .limit(limit)
                .toList();
    }

    private List<RiderCandidate> coordinatesFromDb(UUID riderId) {
        return jdbc.query("""
                        SELECT current_lat, current_lng FROM riders
                         WHERE user_id = ? AND current_lat IS NOT NULL AND current_lng IS NOT NULL
                        """,
                (rs, rowNum) -> new RiderCandidate(riderId, rs.getDouble("current_lat"), rs.getDouble("current_lng"), 0.0),
                riderId);
    }

    private static UUID parseUuid(String value) {
        try {
            return UUID.fromString(value);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void noteRedisFailure(String operation, Exception ex) {
        long now = System.currentTimeMillis();
        long last = lastRedisLog.get();
        if (now - last > LOG_THROTTLE_MS && lastRedisLog.compareAndSet(last, now)) {
            log.warn("Redis {} failed; falling back where possible: {}", operation, ex.getMessage());
        }
    }

    /** Durable rider workload projection. */
    public record RiderState(
            UUID riderId,
            int capacity,
            int activeOrders,
            String vehicleType,
            Double currentLat,
            Double currentLng,
            Instant lastLocationAt,
            boolean active
    ) {
    }

    /** Candidate returned by geo discovery; distance is from the pickup point in kilometres. */
    public record RiderCandidate(UUID riderId, double lat, double lng, double distanceKm) {
    }

    private record RawCandidate(UUID riderId, double lat, double lng, double distanceKm) {
    }
}

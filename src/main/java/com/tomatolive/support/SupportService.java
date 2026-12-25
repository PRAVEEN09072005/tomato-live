package com.tomatolive.support;

import com.tomatolive.common.ApiException;
import com.tomatolive.common.CurrentUser;
import com.tomatolive.common.ErrorCode;
import com.tomatolive.common.Haversine;
import com.tomatolive.config.TomatoProperties;
import com.tomatolive.orders.OrderRow;
import com.tomatolive.orders.OrderService;
import com.tomatolive.orders.OrderStatus;
import com.tomatolive.tracking.EtaCalculator;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M7 — AI support without hallucination.
 *
 * <p>There is deliberately no generative model call. The "AI" layer is a deterministic planner:
 * it resolves the order id, invokes {@link OrderLookupTool}, {@link RiderAvailabilityTool} and
 * {@link EtaCalculator}, then applies explicit threshold rules to select one {@link DelayReason}
 * and renders an answer exclusively from those tool results. Unknown or unavailable data is
 * reported as unavailable, never invented.</p>
 */
@Service
public class SupportService {

    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final List<String> TOOLS_USED = List.of(
            "order_lookup", "dispatch_offer_lookup", "rider_availability", "haversine_eta");

    private final OrderService orderService;
    private final OrderLookupTool orderLookup;
    private final RiderAvailabilityTool availabilityTool;
    private final EtaCalculator etaCalculator;
    private final TomatoProperties properties;

    public SupportService(OrderService orderService, OrderLookupTool orderLookup,
                          RiderAvailabilityTool availabilityTool, EtaCalculator etaCalculator,
                          TomatoProperties properties) {
        this.orderService = orderService;
        this.orderLookup = orderLookup;
        this.availabilityTool = availabilityTool;
        this.etaCalculator = etaCalculator;
        this.properties = properties;
    }

    public SupportResponse ask(SupportRequest request, CurrentUser actor) {
        UUID orderId = resolveOrderId(request);
        // Reuse the order module's RBAC + existence check; unauthorized users never reach the tools.
        orderService.get(orderId, actor);

        OrderLookupTool.OrderSnapshot snapshot = orderLookup.lookup(orderId);
        OrderRow order = snapshot.order();
        OrderLookupTool.RestaurantInfo restaurant = snapshot.restaurant();
        OrderLookupTool.OfferStats offers = snapshot.offers();
        Instant now = snapshot.now();

        RiderAvailabilityTool.Availability availability = availabilityTool.inspect(order, restaurant, now);
        EtaCalculator.EtaResult riderEta = etaCalculator.calculate(order, order.riderId(),
                availability.assignedRiderLat(), availability.assignedRiderLng());

        SupportProperties thresholds = new SupportProperties(
                properties.getSupport().getKitchenPrepDelaySeconds(),
                properties.getSupport().getTransitGraceSeconds(),
                properties.getSupport().getDispatchTimeoutSeconds(),
                properties.getSupport().getHandoverSeconds(),
                properties.getTracking().getRiderSpeedKmh());

        long orderAge = ageSeconds(order.createdAt(), now);
        Long acceptedAge = order.acceptedAt() == null ? null : ageSeconds(order.acceptedAt(), now);
        Long readyAge = order.readyAt() == null ? null : ageSeconds(order.readyAt(), now);
        Long pickedUpAge = order.pickedUpAt() == null ? null : ageSeconds(order.pickedUpAt(), now);

        double baselineDistanceKm = Haversine.distanceKm(
                restaurant.lat(), restaurant.lng(), order.deliveryLat(), order.deliveryLng());
        long baselineTravelSeconds = Haversine.travelSeconds(baselineDistanceKm, thresholds.riderSpeedKmh());
        long baselineTransitSeconds = baselineTravelSeconds + thresholds.handoverSeconds();
        long expectedRemainingSeconds = pickedUpAge == null
                ? baselineTransitSeconds : Math.max(0L, baselineTransitSeconds - pickedUpAge);

        boolean pendingOfferActive = "PENDING".equals(offers.latestStatus())
                && offers.latestExpiresAt() != null
                && offers.latestExpiresAt().isAfter(now);
        Long pendingOfferExpiresIn = pendingOfferActive
                ? Math.max(0L, Duration.between(now, offers.latestExpiresAt()).toSeconds()) : null;

        // ------------------------------------------------------------------
        // Deterministic diagnosis + ETA
        // ------------------------------------------------------------------
        DelayReason reason = DelayReason.NONE;
        long delayMinutes = 0L;
        long etaSeconds;
        long etaMinutes;
        Long kitchenElapsed = null;

        switch (order.status()) {
            case DELIVERED, CANCELLED -> {
                etaSeconds = 0L;
                etaMinutes = 0L;
            }
            case PLACED -> {
                etaSeconds = baselineTransitSeconds;
                etaMinutes = toMinutes(etaSeconds);
                if (!"SUCCEEDED".equals(order.paymentStatus())) {
                    reason = DelayReason.PAYMENT_PENDING;
                    delayMinutes = minutesAtLeastOne(orderAge);
                } else if (orderAge > thresholds.kitchenPrepDelaySeconds()) {
                    reason = DelayReason.KITCHEN_PREP_DELAY;
                    kitchenElapsed = orderAge;
                    delayMinutes = minutesAtLeastOne(orderAge - thresholds.kitchenPrepDelaySeconds());
                }
            }
            case ACCEPTED -> {
                etaSeconds = baselineTransitSeconds;
                etaMinutes = toMinutes(etaSeconds);
                long elapsed = acceptedAge == null ? orderAge : acceptedAge;
                if (elapsed > thresholds.kitchenPrepDelaySeconds()) {
                    reason = DelayReason.KITCHEN_PREP_DELAY;
                    kitchenElapsed = elapsed;
                    delayMinutes = minutesAtLeastOne(elapsed - thresholds.kitchenPrepDelaySeconds());
                }
            }
            case READY -> {
                long readyElapsed = readyAge == null ? 0L : readyAge;
                if (order.riderId() != null) {
                    // Rider already assigned; estimate from the rider's live position when available.
                    etaSeconds = riderEta.available() && riderEta.etaSeconds() != null
                            ? riderEta.etaSeconds() + thresholds.handoverSeconds()
                            : baselineTransitSeconds;
                    etaMinutes = toMinutes(etaSeconds);
                } else {
                    etaSeconds = baselineTransitSeconds;
                    etaMinutes = toMinutes(etaSeconds);
                    if (pendingOfferActive) {
                        // An offer is still inside its response window. Only a previously expired
                        // offer (or an unusually long pending window) counts as a dispatch timeout.
                        if (offers.expired() > 0) {
                            reason = DelayReason.DISPATCH_TIMEOUT;
                            delayMinutes = minutesAtLeastOne(Math.max(1L, readyElapsed));
                        } else if (readyElapsed > thresholds.dispatchTimeoutSeconds()) {
                            reason = DelayReason.DISPATCH_TIMEOUT;
                            delayMinutes = minutesAtLeastOne(readyElapsed - thresholds.dispatchTimeoutSeconds());
                        }
                    } else if (offers.expired() > 0) {
                        reason = DelayReason.DISPATCH_TIMEOUT;
                        delayMinutes = minutesAtLeastOne(Math.max(1L, readyElapsed));
                    } else if (availability.eligibleRidersWithinRadius() == 0) {
                        reason = DelayReason.NO_RIDER_AVAILABLE;
                        delayMinutes = minutesAtLeastOne(Math.max(1L, readyElapsed));
                    } else if (readyElapsed > thresholds.dispatchTimeoutSeconds()) {
                        reason = DelayReason.DISPATCH_TIMEOUT;
                        delayMinutes = minutesAtLeastOne(readyElapsed - thresholds.dispatchTimeoutSeconds());
                    }
                }
            }
            case PICKED_UP -> {
                long elapsed = pickedUpAge == null ? 0L : pickedUpAge;
                Long actualRemaining = riderEta.available() ? riderEta.etaSeconds() : null;
                etaSeconds = actualRemaining != null ? actualRemaining : expectedRemainingSeconds;
                etaMinutes = toMinutes(etaSeconds);

                if (elapsed > baselineTransitSeconds + thresholds.transitGraceSeconds()) {
                    reason = DelayReason.TRAFFIC_OR_TRANSIT_DELAY;
                    delayMinutes = minutesAtLeastOne(
                            elapsed - baselineTransitSeconds - thresholds.transitGraceSeconds());
                } else if (actualRemaining != null
                        && actualRemaining > expectedRemainingSeconds + thresholds.transitGraceSeconds()) {
                    reason = DelayReason.TRAFFIC_OR_TRANSIT_DELAY;
                    delayMinutes = minutesAtLeastOne(
                            actualRemaining - expectedRemainingSeconds - thresholds.transitGraceSeconds());
                }
            }
            default -> {
                etaSeconds = 0L;
                etaMinutes = 0L;
            }
        }

        // ------------------------------------------------------------------
        // Grounded facts map (tool outputs only)
        // ------------------------------------------------------------------
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("order_id", order.id().toString());
        facts.put("status", order.status().name());
        facts.put("payment_status", order.paymentStatus());
        facts.put("total", order.total());
        facts.put("currency", order.currency());
        facts.put("order_age_seconds", orderAge);
        putIfPresent(facts, "accepted_age_seconds", acceptedAge);
        putIfPresent(facts, "ready_age_seconds", readyAge);
        putIfPresent(facts, "picked_up_age_seconds", pickedUpAge);
        putIfPresent(facts, "kitchen_elapsed_seconds", kitchenElapsed);

        Map<String, Object> restaurantFacts = new LinkedHashMap<>();
        restaurantFacts.put("id", order.restaurantId().toString());
        restaurantFacts.put("name", restaurant.name());
        restaurantFacts.put("lat", restaurant.lat());
        restaurantFacts.put("lng", restaurant.lng());
        restaurantFacts.put("prep_time_seconds", restaurant.prepTimeSeconds());
        facts.put("restaurant", restaurantFacts);

        Map<String, Object> offerFacts = new LinkedHashMap<>();
        offerFacts.put("total", offers.total());
        offerFacts.put("pending", offers.pending());
        offerFacts.put("expired", offers.expired());
        offerFacts.put("rejected", offers.rejected());
        offerFacts.put("accepted", offers.accepted());
        offerFacts.put("cancelled", offers.cancelled());
        offerFacts.put("latest_status", offers.latestStatus());
        offerFacts.put("pending_active", pendingOfferActive);
        putIfPresent(offerFacts, "pending_expires_in_seconds", pendingOfferExpiresIn);
        facts.put("offers", offerFacts);

        Map<String, Object> riderFacts = new LinkedHashMap<>();
        riderFacts.put("online_within_radius", availability.onlineRidersWithinRadius());
        riderFacts.put("eligible_within_radius", availability.eligibleRidersWithinRadius());
        riderFacts.put("search_radius_km", availability.radiusKm());
        riderFacts.put("eligible_rider_ids", availability.eligibleRiderIds().stream().map(UUID::toString).toList());
        if (order.riderId() != null) {
            riderFacts.put("assigned_rider_id", order.riderId().toString());
            riderFacts.put("assigned_rider_online", availability.assignedRiderOnline());
            putIfPresent(riderFacts, "assigned_rider_lat", availability.assignedRiderLat());
            putIfPresent(riderFacts, "assigned_rider_lng", availability.assignedRiderLng());
            putIfPresent(riderFacts, "assigned_rider_location_age_seconds",
                    availability.assignedRiderLocationAgeSeconds());
        }
        facts.put("riders", riderFacts);

        Map<String, Object> etaFacts = new LinkedHashMap<>();
        etaFacts.put("baseline_route_km", Haversine.round2(baselineDistanceKm));
        etaFacts.put("baseline_travel_seconds", baselineTravelSeconds);
        etaFacts.put("baseline_transit_seconds", baselineTransitSeconds);
        etaFacts.put("expected_remaining_seconds", expectedRemainingSeconds);
        etaFacts.put("rider_location_available", riderEta.available());
        putIfPresent(etaFacts, "rider_to_dropoff_km", riderEta.distanceKm());
        putIfPresent(etaFacts, "rider_to_dropoff_eta_seconds", riderEta.etaSeconds());
        etaFacts.put("eta_seconds", etaSeconds);
        etaFacts.put("eta_minutes", etaMinutes);
        facts.put("eta", etaFacts);

        Map<String, Object> thresholdFacts = new LinkedHashMap<>();
        thresholdFacts.put("kitchen_prep_delay_seconds", thresholds.kitchenPrepDelaySeconds());
        thresholdFacts.put("dispatch_timeout_seconds", thresholds.dispatchTimeoutSeconds());
        thresholdFacts.put("transit_grace_seconds", thresholds.transitGraceSeconds());
        thresholdFacts.put("handover_seconds", thresholds.handoverSeconds());
        thresholdFacts.put("rider_speed_kmh", thresholds.riderSpeedKmh());
        facts.put("thresholds", thresholdFacts);

        String answer = renderAnswer(order, availability, offers, pendingOfferActive, pendingOfferExpiresIn,
                reason, delayMinutes, etaSeconds, etaMinutes, baselineTransitSeconds,
                pickedUpAge, expectedRemainingSeconds, riderEta, kitchenElapsed, thresholds);

        return new SupportResponse(answer, orderId, order.status().name(), order.paymentStatus(),
                reason, delayMinutes, etaSeconds, etaMinutes, TOOLS_USED, facts, Instant.now());
    }

    // ---------------------------------------------------------------------
    // Answer rendering — every clause is derived from a tool fact.
    // ---------------------------------------------------------------------

    private String renderAnswer(OrderRow order, RiderAvailabilityTool.Availability availability,
                                OrderLookupTool.OfferStats offers, boolean pendingOfferActive,
                                Long pendingOfferExpiresIn, DelayReason reason, long delayMinutes,
                                long etaSeconds, long etaMinutes, long baselineTransitSeconds,
                                Long pickedUpAge, long expectedRemainingSeconds,
                                EtaCalculator.EtaResult riderEta, Long kitchenElapsed,
                                SupportProperties thresholds) {
        List<String> sentences = new ArrayList<>();
        sentences.add("Order " + order.id() + " is " + order.status() + " with payment "
                + order.paymentStatus() + " and total " + order.total() + " " + order.currency() + ".");
        if (order.riderId() != null) {
            String ping = availability.assignedRiderLocationAgeSeconds() == null
                    ? "no location ping is recorded"
                    : "last ping was " + availability.assignedRiderLocationAgeSeconds() + "s ago";
            sentences.add("Assigned rider " + order.riderId() + " is "
                    + (availability.assignedRiderOnline() ? "online" : "not currently online")
                    + " and " + ping + ".");
        }
        if (order.status() == OrderStatus.READY && order.riderId() == null) {
            sentences.add("Within " + availability.radiusKm() + " km of the restaurant, "
                    + availability.onlineRidersWithinRadius() + " online rider(s) were found and "
                    + availability.eligibleRidersWithinRadius() + " had spare capacity.");
        }
        if (pendingOfferActive) {
            sentences.add("An active dispatch offer has " + pendingOfferExpiresIn + "s remaining before expiry.");
        }
        if (offers.expired() > 0) {
            sentences.add(offers.expired() + " earlier dispatch offer(s) expired without acceptance.");
        }
        if (riderEta.available() && riderEta.distanceKm() != null) {
            sentences.add("Haversine distance from the rider's last ping to the drop-off is "
                    + riderEta.distanceKm() + " km (about " + riderEta.etaSeconds() + "s at "
                    + thresholds.riderSpeedKmh() + " km/h).");
        }

        String delayClause = switch (reason) {
            case NONE -> (order.status() == OrderStatus.DELIVERED || order.status() == OrderStatus.CANCELLED)
                    ? "No delay applies to a terminal order."
                    : "No delay condition was detected against the configured thresholds.";
            case PAYMENT_PENDING -> "Payment status is " + order.paymentStatus()
                    + ", not SUCCEEDED, so the order cannot be ACCEPTED yet.";
            case KITCHEN_PREP_DELAY -> "Kitchen preparation has taken " + kitchenElapsed
                    + "s, exceeding the configured threshold of " + thresholds.kitchenPrepDelaySeconds() + "s.";
            case NO_RIDER_AVAILABLE -> "No online rider with spare capacity is currently available within "
                    + availability.radiusKm() + " km of the restaurant (online="
                    + availability.onlineRidersWithinRadius() + ", eligible="
                    + availability.eligibleRidersWithinRadius() + ").";
            case DISPATCH_TIMEOUT -> "Dispatch has timed out: expired offers=" + offers.expired()
                    + ", pending offer active=" + pendingOfferActive
                    + ", configured dispatch timeout=" + thresholds.dispatchTimeoutSeconds() + "s.";
            case TRAFFIC_OR_TRANSIT_DELAY -> "Transit is behind the Haversine baseline: elapsed="
                    + (pickedUpAge == null ? 0L : pickedUpAge) + "s, baseline transit="
                    + baselineTransitSeconds + "s, grace=" + thresholds.transitGraceSeconds()
                    + "s, expected remaining=" + expectedRemainingSeconds + "s, rider-route remaining="
                    + (riderEta.available() ? riderEta.etaSeconds() + "s" : "unavailable") + ".";
        };
        sentences.add("Delay reason: " + reason + ". " + delayClause);
        sentences.add("Estimated ETA: " + etaSeconds + "s (" + etaMinutes + " minute(s))."
                + (delayMinutes > 0 ? " Estimated delay: " + delayMinutes + " minute(s)." : ""));
        return String.join(" ", sentences);
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static UUID resolveOrderId(SupportRequest request) {
        if (request.orderId() != null) {
            return request.orderId();
        }
        Matcher matcher = UUID_PATTERN.matcher(request.question() == null ? "" : request.question());
        if (matcher.find()) {
            return UUID.fromString(matcher.group());
        }
        throw ApiException.badRequest(ErrorCode.ORDER_ID_REQUIRED,
                "Provide order_id or include an order UUID in the question", null);
    }

    private static long ageSeconds(Instant then, Instant now) {
        return Math.max(0L, Duration.between(then, now).toSeconds());
    }

    private static long toMinutes(long seconds) {
        return seconds <= 0 ? 0L : (seconds + 59L) / 60L;
    }

    private static long minutesAtLeastOne(long seconds) {
        return Math.max(1L, toMinutes(seconds));
    }

    private static void putIfPresent(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private record SupportProperties(
            long kitchenPrepDelaySeconds,
            long transitGraceSeconds,
            long dispatchTimeoutSeconds,
            long handoverSeconds,
            double riderSpeedKmh
    ) {
    }
}

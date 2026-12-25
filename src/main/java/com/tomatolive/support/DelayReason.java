package com.tomatolive.support;

/** Deterministic delay classification produced only from database and location tool facts. */
public enum DelayReason {
    NONE,
    PAYMENT_PENDING,
    KITCHEN_PREP_DELAY,
    NO_RIDER_AVAILABLE,
    DISPATCH_TIMEOUT,
    TRAFFIC_OR_TRANSIT_DELAY
}

package com.tomatolive.common;

/** Great-circle distance and travel-time helpers shared by tracking, dispatch and support. */
public final class Haversine {

    private static final double EARTH_RADIUS_KM = 6371.0088;

    private Haversine() {
    }

    /** Returns the great-circle distance in kilometres between two WGS84 coordinates. */
    public static double distanceKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(Math.max(0.0, 1.0 - a)));
        return EARTH_RADIUS_KM * c;
    }

    /** Converts distance to rounded-up seconds of travel at the supplied speed. */
    public static long travelSeconds(double distanceKm, double speedKmh) {
        if (speedKmh <= 0 || distanceKm <= 0) {
            return 0L;
        }
        return (long) Math.ceil((distanceKm / speedKmh) * 3600.0);
    }

    public static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}

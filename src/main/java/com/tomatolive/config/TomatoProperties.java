package com.tomatolive.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed application settings under the {@code tomato.*} prefix.
 * Every operational threshold is externalised so tests and deployments can tune it.
 */
@ConfigurationProperties(prefix = "tomato")
public class TomatoProperties {

    private final Jwt jwt = new Jwt();
    private final Payment payment = new Payment();
    private final Rider rider = new Rider();
    private final Dispatch dispatch = new Dispatch();
    private final Tracking tracking = new Tracking();
    private final Support support = new Support();
    private final DemoData demoData = new DemoData();
    private final Eval eval = new Eval();

    public Jwt getJwt() { return jwt; }
    public Payment getPayment() { return payment; }
    public Rider getRider() { return rider; }
    public Dispatch getDispatch() { return dispatch; }
    public Tracking getTracking() { return tracking; }
    public Support getSupport() { return support; }
    public DemoData getDemoData() { return demoData; }
    public Eval getEval() { return eval; }

    public static class Jwt {
        private String secret = "";
        private long ttlSeconds = 86400;

        public String getSecret() { return secret; }
        public void setSecret(String secret) { this.secret = secret; }
        public long getTtlSeconds() { return ttlSeconds; }
        public void setTtlSeconds(long ttlSeconds) { this.ttlSeconds = ttlSeconds; }
    }

    public static class Payment {
        private String webhookSecret = "";
        private long toleranceSeconds = 300;

        public String getWebhookSecret() { return webhookSecret; }
        public void setWebhookSecret(String webhookSecret) { this.webhookSecret = webhookSecret; }
        public long getToleranceSeconds() { return toleranceSeconds; }
        public void setToleranceSeconds(long toleranceSeconds) { this.toleranceSeconds = toleranceSeconds; }
    }

    public static class Rider {
        private int locationPingSeconds = 5;
        private int onlineTtlSeconds = 60;
        private String geoKey = "riders:geo";
        private String onlineKeyPrefix = "rider:online:";

        public int getLocationPingSeconds() { return locationPingSeconds; }
        public void setLocationPingSeconds(int locationPingSeconds) { this.locationPingSeconds = locationPingSeconds; }
        public int getOnlineTtlSeconds() { return onlineTtlSeconds; }
        public void setOnlineTtlSeconds(int onlineTtlSeconds) { this.onlineTtlSeconds = onlineTtlSeconds; }
        public String getGeoKey() { return geoKey; }
        public void setGeoKey(String geoKey) { this.geoKey = geoKey; }
        public String getOnlineKeyPrefix() { return onlineKeyPrefix; }
        public void setOnlineKeyPrefix(String onlineKeyPrefix) { this.onlineKeyPrefix = onlineKeyPrefix; }
    }

    public static class Dispatch {
        private boolean enabled = true;
        private int offerTimeoutSeconds = 30;
        private double radiusKm = 5.0;
        private int candidateLimit = 100;
        private long pollIntervalMs = 150;
        private long expiryIntervalMs = 200;
        private long retryScanIntervalMs = 1000;
        private int retryWindowMinutes = 30;
        private String queueKey = "dispatch:queue";
        private String queuedSetKey = "dispatch:queued";

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public int getOfferTimeoutSeconds() { return offerTimeoutSeconds; }
        public void setOfferTimeoutSeconds(int offerTimeoutSeconds) { this.offerTimeoutSeconds = offerTimeoutSeconds; }
        public double getRadiusKm() { return radiusKm; }
        public void setRadiusKm(double radiusKm) { this.radiusKm = radiusKm; }
        public int getCandidateLimit() { return candidateLimit; }
        public void setCandidateLimit(int candidateLimit) { this.candidateLimit = candidateLimit; }
        public long getPollIntervalMs() { return pollIntervalMs; }
        public void setPollIntervalMs(long pollIntervalMs) { this.pollIntervalMs = pollIntervalMs; }
        public long getExpiryIntervalMs() { return expiryIntervalMs; }
        public void setExpiryIntervalMs(long expiryIntervalMs) { this.expiryIntervalMs = expiryIntervalMs; }
        public long getRetryScanIntervalMs() { return retryScanIntervalMs; }
        public void setRetryScanIntervalMs(long retryScanIntervalMs) { this.retryScanIntervalMs = retryScanIntervalMs; }
        public int getRetryWindowMinutes() { return retryWindowMinutes; }
        public void setRetryWindowMinutes(int retryWindowMinutes) { this.retryWindowMinutes = retryWindowMinutes; }
        public String getQueueKey() { return queueKey; }
        public void setQueueKey(String queueKey) { this.queueKey = queueKey; }
        public String getQueuedSetKey() { return queuedSetKey; }
        public void setQueuedSetKey(String queuedSetKey) { this.queuedSetKey = queuedSetKey; }
    }

    public static class Tracking {
        private double riderSpeedKmh = 20.0;
        private long heartbeatIntervalMs = 15000;

        public double getRiderSpeedKmh() { return riderSpeedKmh; }
        public void setRiderSpeedKmh(double riderSpeedKmh) { this.riderSpeedKmh = riderSpeedKmh; }
        public long getHeartbeatIntervalMs() { return heartbeatIntervalMs; }
        public void setHeartbeatIntervalMs(long heartbeatIntervalMs) { this.heartbeatIntervalMs = heartbeatIntervalMs; }
    }

    public static class Support {
        private long kitchenPrepDelaySeconds = 300;
        private long transitGraceSeconds = 60;
        private long dispatchTimeoutSeconds = 45;
        private long handoverSeconds = 120;

        public long getKitchenPrepDelaySeconds() { return kitchenPrepDelaySeconds; }
        public void setKitchenPrepDelaySeconds(long kitchenPrepDelaySeconds) { this.kitchenPrepDelaySeconds = kitchenPrepDelaySeconds; }
        public long getTransitGraceSeconds() { return transitGraceSeconds; }
        public void setTransitGraceSeconds(long transitGraceSeconds) { this.transitGraceSeconds = transitGraceSeconds; }
        public long getDispatchTimeoutSeconds() { return dispatchTimeoutSeconds; }
        public void setDispatchTimeoutSeconds(long dispatchTimeoutSeconds) { this.dispatchTimeoutSeconds = dispatchTimeoutSeconds; }
        public long getHandoverSeconds() { return handoverSeconds; }
        public void setHandoverSeconds(long handoverSeconds) { this.handoverSeconds = handoverSeconds; }
    }

    public static class DemoData {
        private boolean enabled = true;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }

    public static class Eval {
        private boolean enabled = false;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
    }
}

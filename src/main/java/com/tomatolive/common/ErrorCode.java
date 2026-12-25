package com.tomatolive.common;

/** Canonical machine-readable error codes; HTTP status carries the category as well. */
public final class ErrorCode {

    public static final String VALIDATION_ERROR = "VALIDATION_ERROR";
    public static final String INVALID_REQUEST = "INVALID_REQUEST";
    public static final String INVALID_PARAMETER = "INVALID_PARAMETER";
    public static final String UNAUTHORIZED = "UNAUTHORIZED";
    public static final String INVALID_CREDENTIALS = "INVALID_CREDENTIALS";
    public static final String FORBIDDEN = "FORBIDDEN";
    public static final String NOT_FOUND = "NOT_FOUND";
    public static final String METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    public static final String UNSUPPORTED_MEDIA_TYPE = "UNSUPPORTED_MEDIA_TYPE";
    public static final String CONFLICT = "CONFLICT";
    public static final String DATA_CONFLICT = "DATA_CONFLICT";
    public static final String EMAIL_ALREADY_REGISTERED = "EMAIL_ALREADY_REGISTERED";
    public static final String ILLEGAL_TRANSITION = "ILLEGAL_TRANSITION";
    public static final String PAYMENT_NOT_VERIFIED = "PAYMENT_NOT_VERIFIED";
    public static final String RIDER_NOT_FOUND = "RIDER_NOT_FOUND";
    public static final String OFFER_NOT_FOUND = "OFFER_NOT_FOUND";
    public static final String OFFER_EXPIRED = "OFFER_EXPIRED";
    public static final String OFFER_ALREADY_HANDLED = "OFFER_ALREADY_HANDLED";
    public static final String ORDER_NOT_AVAILABLE = "ORDER_NOT_AVAILABLE";
    public static final String RIDER_CAPACITY_FULL = "RIDER_CAPACITY_FULL";
    public static final String INVALID_SIGNATURE = "INVALID_SIGNATURE";
    public static final String STALE_WEBHOOK = "STALE_WEBHOOK";
    public static final String INVALID_WEBHOOK_PAYLOAD = "INVALID_WEBHOOK_PAYLOAD";
    public static final String ORDER_ID_REQUIRED = "ORDER_ID_REQUIRED";
    public static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private ErrorCode() {
    }
}

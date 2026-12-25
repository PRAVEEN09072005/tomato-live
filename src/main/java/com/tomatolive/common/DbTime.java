package com.tomatolive.common;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * JDBC time binding helper.
 *
 * <p>The PostgreSQL JDBC driver cannot bind {@link Instant} directly via {@code setObject}
 * without an explicit SQL type. Domains use {@code Instant} in memory, while
 * {@link OffsetDateTime} in UTC binds cleanly to {@code TIMESTAMPTZ} columns everywhere.</p>
 */
public final class DbTime {

    private DbTime() {
    }

    public static OffsetDateTime ts(Instant instant) {
        return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}

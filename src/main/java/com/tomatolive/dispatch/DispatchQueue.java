package com.tomatolive.dispatch;

import com.tomatolive.config.TomatoProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Asynchronous, at-most-once-enqueued dispatch queue.
 *
 * <p>Redis structures:</p>
 * <ul>
 *   <li>{@code dispatch:queue} — LIST; {@code LPUSH} on enqueue, atomic {@code RPOP} by worker.</li>
 *   <li>{@code dispatch:queued} — SET used to coalesce duplicate enqueue requests while queued.</li>
 * </ul>
 *
 * <p>The pop+SREM pair runs as one Lua script so a concurrent enqueue cannot be lost between
 * the two commands. If Redis is unavailable the queue degrades to a JVM-local buffer; the
 * database retry scanner still recovers READY orders after a crash.</p>
 */
@Component
public class DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(DispatchQueue.class);
    private static final long LOG_THROTTLE_MS = 10_000L;

    /** Atomically pops the oldest queued order and clears its dedupe marker. */
    private static final String POP_SCRIPT = """
            local value = redis.call('RPOP', KEYS[1])
            if value then
                redis.call('SREM', KEYS[2], value)
            end
            return value
            """;

    /**
     * Atomically claims the dedupe slot and pushes the job. A crash can therefore never leave
     * the order marked as queued without actually being in the list.
     */
    private static final String ENQUEUE_SCRIPT = """
            local added = redis.call('SADD', KEYS[2], ARGV[1])
            if added == 1 then
                redis.call('LPUSH', KEYS[1], ARGV[1])
            end
            return added
            """;

    private final StringRedisTemplate redis;
    private final String queueKey;
    private final String queuedSetKey;
    private final DefaultRedisScript<String> popScript;
    private final DefaultRedisScript<Long> enqueueScript;
    private final ConcurrentLinkedQueue<UUID> localQueue = new ConcurrentLinkedQueue<>();
    private final java.util.Set<UUID> localQueued = ConcurrentHashMap.newKeySet();
    private final AtomicLong lastFallbackLog = new AtomicLong(0L);

    public DispatchQueue(StringRedisTemplate redis, TomatoProperties properties) {
        this.redis = redis;
        this.queueKey = properties.getDispatch().getQueueKey();
        this.queuedSetKey = properties.getDispatch().getQueuedSetKey();
        this.popScript = new DefaultRedisScript<>(POP_SCRIPT, String.class);
        this.enqueueScript = new DefaultRedisScript<>(ENQUEUE_SCRIPT, Long.class);
    }

    /**
     * Enqueues an order for asynchronous dispatch.
     *
     * @return true if this call added the order, false if it was already queued
     */
    public boolean enqueue(UUID orderId) {
        if (orderId == null) {
            return false;
        }
        try {
            Long added = redis.execute(enqueueScript, List.of(queueKey, queuedSetKey), orderId.toString());
            return added != null && added == 1L;
        } catch (DataAccessException ex) {
            noteFallback(ex);
            if (localQueued.add(orderId)) {
                localQueue.offer(orderId);
                return true;
            }
            return false;
        }
    }

    /** Returns the next order id, preferring the local failover buffer, or {@code null} when idle. */
    public UUID dequeue() {
        UUID local = localQueue.poll();
        if (local != null) {
            localQueued.remove(local);
            return local;
        }
        try {
            String value = redis.execute(popScript, List.of(queueKey, queuedSetKey));
            if (value == null || value.isBlank()) {
                return null;
            }
            return UUID.fromString(value);
        } catch (DataAccessException | IllegalArgumentException ex) {
            noteFallback(ex);
            return null;
        }
    }

    /** Exposed for health diagnostics and the simulator. */
    public long redisQueueDepth() {
        try {
            Long size = redis.opsForList().size(queueKey);
            return size == null ? 0L : size;
        } catch (DataAccessException ex) {
            return -1L;
        }
    }

    private void noteFallback(Exception ex) {
        long now = System.currentTimeMillis();
        long last = lastFallbackLog.get();
        if (now - last > LOG_THROTTLE_MS && lastFallbackLog.compareAndSet(last, now)) {
            log.warn("Redis dispatch queue unavailable; using database retry/local fallback: {}", ex.getMessage());
        }
    }
}

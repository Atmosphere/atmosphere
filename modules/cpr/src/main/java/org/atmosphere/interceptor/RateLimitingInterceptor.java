/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.interceptor;

import org.atmosphere.cpr.Action;
import org.atmosphere.cpr.ApplicationConfig;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereInterceptorAdapter;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceEvent;
import org.atmosphere.cpr.AtmosphereResourceEventListenerAdapter;
import org.atmosphere.cpr.FrameworkConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Per-client rate-limiting interceptor using a token-bucket algorithm.
 * Configurable via {@code org.atmosphere.rateLimit.maxMessages},
 * {@code org.atmosphere.rateLimit.windowSeconds}, and
 * {@code org.atmosphere.rateLimit.policy} (drop or disconnect).
 *
 * @since 4.0
 */
public class RateLimitingInterceptor extends AtmosphereInterceptorAdapter {

    private static final Logger logger = LoggerFactory.getLogger(RateLimitingInterceptor.class);

    /**
     * Rate limit exceeded policy.
     */
    public enum Policy {
        /** Silently drop the message, keeping the connection alive. */
        DROP,
        /** Disconnect the offending client. */
        DISCONNECT
    }

    private int maxMessages = 100;
    private long windowNanos = 60_000_000_000L;
    private Policy policy = Policy.DROP;

    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Set<String> registeredListeners = ConcurrentHashMap.newKeySet();
    private final AtomicLong nextEviction = new AtomicLong(System.nanoTime());
    private final AtomicLong totalDropped = new AtomicLong();
    private final AtomicLong totalDisconnected = new AtomicLong();

    @Override
    public void configure(AtmosphereConfig config) {
        maxMessages = Integer.parseInt(
                config.getInitParameter(ApplicationConfig.RATE_LIMIT_MAX_MESSAGES, "100"));
        int windowSeconds = Integer.parseInt(
                config.getInitParameter(ApplicationConfig.RATE_LIMIT_WINDOW_SECONDS, "60"));
        windowNanos = windowSeconds * 1_000_000_000L;
        var policyStr = config.getInitParameter(ApplicationConfig.RATE_LIMIT_POLICY, "drop");
        policy = "disconnect".equalsIgnoreCase(policyStr) ? Policy.DISCONNECT : Policy.DROP;
        logger.info("Rate limiting configured: {} messages/{} seconds, policy={}",
                maxMessages, windowSeconds, policy);
    }

    @Override
    public Action inspect(AtmosphereResource r) {
        super.inspect(r);

        evictIdleBuckets();
        var uuid = r.uuid();
        var bucket = buckets.computeIfAbsent(uuid,
                k -> new TokenBucket(maxMessages, windowNanos));

        var request = r.getRequest();
        if (bucket.tryConsume()) {
            // The frames of a WebSocket share the attributes of its handshake.
            if (request != null && request.getAttribute(FrameworkConfig.REJECTED_REQUEST) == this) {
                request.removeAttribute(FrameworkConfig.REJECTED_REQUEST);
            }
            return Action.CONTINUE;
        }

        // Rate limit exceeded
        return switch (policy) {
            case DROP -> {
                totalDropped.incrementAndGet();
                logger.debug("Rate limit exceeded for client {}, dropping message", uuid);
                // The interceptors' postInspect still runs.
                if (request != null && request.getAttribute(FrameworkConfig.REJECTED_REQUEST) == null) {
                    request.setAttribute(FrameworkConfig.REJECTED_REQUEST, this);
                }
                yield Action.SKIP_ATMOSPHEREHANDLER;
            }
            case DISCONNECT -> {
                totalDisconnected.incrementAndGet();
                logger.warn("Rate limit exceeded for client {}, disconnecting", uuid);
                try {
                    r.close();
                } catch (Exception e) {
                    logger.debug("Error closing rate-limited resource {}", uuid, e);
                }
                yield Action.CANCELLED;
            }
        };
    }

    @Override
    public void postInspect(AtmosphereResource r) {
        if (!r.isSuspended() && r.transport() != AtmosphereResource.TRANSPORT.WEBSOCKET) {
            // The request is over and nothing will tell of its end: its bucket is evicted once idle.
            return;
        }
        var uuid = r.uuid();
        // Register cleanup listener only once per resource to avoid growing the listener list
        if (buckets.containsKey(uuid) && registeredListeners.add(uuid)) {
            r.addEventListener(new AtmosphereResourceEventListenerAdapter() {
                @Override
                public void onDisconnect(AtmosphereResourceEvent event) {
                    buckets.remove(uuid);
                    registeredListeners.remove(uuid);
                }

                @Override
                public void onClose(AtmosphereResourceEvent event) {
                    buckets.remove(uuid);
                    registeredListeners.remove(uuid);
                }

                @Override
                public void onResume(AtmosphereResourceEvent event) {
                    // The client of a long-poll comes back, to the same bucket.
                    registeredListeners.remove(uuid);
                }
            });
        }
    }

    /** A bucket nothing was taken from for a whole window is full again, as a new one is. */
    private void evictIdleBuckets() {
        long now = System.nanoTime();
        long due = nextEviction.get();
        if (now - due >= 0 && nextEviction.compareAndSet(due, now + windowNanos)) {
            buckets.values().removeIf(bucket -> bucket.idleAt(now));
        }
    }

    @Override
    public void destroy() {
        buckets.clear();
        registeredListeners.clear();
    }

    /**
     * @return total messages dropped due to rate limiting
     */
    public long totalDropped() {
        return totalDropped.get();
    }

    /**
     * @return total clients disconnected due to rate limiting
     */
    public long totalDisconnected() {
        return totalDisconnected.get();
    }

    /**
     * @return the configured max messages per window
     */
    public int maxMessages() {
        return maxMessages;
    }

    /**
     * @return the configured policy
     */
    public Policy policy() {
        return policy;
    }

    /**
     * @return the number of currently tracked clients
     */
    public int trackedClients() {
        return buckets.size();
    }

    @Override
    public PRIORITY priority() {
        return InvokationOrder.BEFORE_DEFAULT;
    }

    @Override
    public String toString() {
        return "RateLimitingInterceptor{maxMessages=" + maxMessages
                + ", windowNanos=" + windowNanos + ", policy=" + policy + "}";
    }

    /**
     * Token bucket rate limiter. Each bucket holds up to {@code maxTokens} tokens
     * and refills at a constant rate over the configured window.
     */
    static final class TokenBucket {
        private final int maxTokens;
        private final long windowNanos;
        private final ReentrantLock lock = new ReentrantLock();
        private double tokens;
        private long lastRefillNanos;

        TokenBucket(int maxTokens, long windowNanos) {
            this.maxTokens = maxTokens;
            this.windowNanos = windowNanos;
            this.tokens = maxTokens;
            this.lastRefillNanos = System.nanoTime();
        }

        boolean tryConsume() {
            lock.lock();
            try {
                refill();
                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    return true;
                }
                return false;
            } finally {
                lock.unlock();
            }
        }

        boolean idleAt(long now) {
            lock.lock();
            try {
                return now - lastRefillNanos >= windowNanos;
            } finally {
                lock.unlock();
            }
        }

        private void refill() {
            long now = System.nanoTime();
            long elapsed = now - lastRefillNanos;
            if (elapsed <= 0) {
                return;
            }
            // Add tokens proportional to elapsed time
            double newTokens = ((double) elapsed / windowNanos) * maxTokens;
            tokens = Math.min(maxTokens, tokens + newTokens);
            lastRefillNanos = now;
        }
    }
}

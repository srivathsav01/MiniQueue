package com.sri.miniqueue.config;

import com.sri.miniqueue.entity.Queue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The delivery rules for a queue: how long a consumer may hold a message (lease), how many
 * failed attempts it gets (max retries), and how long a nacked message waits (backoff).
 * A queue's own setting wins; null means the broker-wide default from application.yaml.
 *
 * One place for these, so the service, the scheduler and the API responses can never
 * disagree about what a queue's effective setting is.
 */
@Component
public class DeliveryPolicy {

    // Must match the CHECK constraints in V8__leases.sql and V10__retry_backoff_and_queue_max_retries.sql
    public static final int MIN_LEASE_SECONDS = 5;
    public static final int MAX_LEASE_SECONDS = 43_200;
    public static final int MIN_MAX_RETRIES = 1;
    public static final int MAX_MAX_RETRIES = 100;

    private final int defaultLeaseSeconds;
    private final int defaultMaxRetries;
    private final Duration backoffInitial;
    private final Duration backoffMax;

    public DeliveryPolicy(@Value("${miniqueue.lease.default-seconds:600}") int defaultLeaseSeconds,
                          @Value("${miniqueue.redelivery.max-retries:3}") int defaultMaxRetries,
                          @Value("${miniqueue.redelivery.backoff-initial:1s}") Duration backoffInitial,
                          @Value("${miniqueue.redelivery.backoff-max:60s}") Duration backoffMax) {
        // Fail at startup, not on the first message, when a default could never be stored on a queue
        if (defaultLeaseSeconds < MIN_LEASE_SECONDS || defaultLeaseSeconds > MAX_LEASE_SECONDS) {
            throw new IllegalStateException("miniqueue.lease.default-seconds must be between "
                    + MIN_LEASE_SECONDS + " and " + MAX_LEASE_SECONDS);
        }
        if (defaultMaxRetries < MIN_MAX_RETRIES || defaultMaxRetries > MAX_MAX_RETRIES) {
            throw new IllegalStateException("miniqueue.redelivery.max-retries must be between "
                    + MIN_MAX_RETRIES + " and " + MAX_MAX_RETRIES);
        }
        if (backoffInitial.isNegative() || backoffMax.compareTo(backoffInitial) < 0) {
            throw new IllegalStateException("need 0 <= miniqueue.redelivery.backoff-initial <= backoff-max");
        }
        this.defaultLeaseSeconds = defaultLeaseSeconds;
        this.defaultMaxRetries = defaultMaxRetries;
        this.backoffInitial = backoffInitial;
        this.backoffMax = backoffMax;
    }

    public int leaseSecondsFor(Queue queue) {
        return queue.getLeaseSeconds() != null ? queue.getLeaseSeconds() : defaultLeaseSeconds;
    }

    public int maxRetriesFor(Queue queue) {
        return queue.getMaxRetries() != null ? queue.getMaxRetries() : defaultMaxRetries;
    }

    /**
     * How long a message waits after its n-th failed attempt: initial, doubled for every
     * further failure, capped at max (1s, 2s, 4s... 60s by default).
     *
     * With "equal jitter": a random time between half that value and the full value. When a
     * downstream service goes down, every message fails at once; without jitter they would all
     * come back at the same moment and hit it as one wave again.
     *
     * Zero when backoff-initial is 0s: nacked messages are available again right away.
     */
    public Duration backoffAfter(int failedAttempts) {
        long initial = backoffInitial.toMillis();
        if (initial == 0) {
            return Duration.ZERO;
        }
        int doublings = Math.min(Math.max(failedAttempts - 1, 0), 30); // 2^30 seconds is far past any cap
        long capped = Math.min(initial << doublings, backoffMax.toMillis());
        long half = capped / 2;
        return Duration.ofMillis(half + ThreadLocalRandom.current().nextLong(capped - half + 1));
    }
}
package com.sri.miniqueue.config;

import com.sri.miniqueue.entity.Queue;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Plain unit test: the policy is arithmetic, so no Spring and no database. */
class DeliveryPolicyTest {

    private final DeliveryPolicy policy = new DeliveryPolicy(600, 3, Duration.ofSeconds(1), Duration.ofSeconds(8));

    @Test
    void backoffDoublesWithEveryFailureUpToTheCapWithJitter() {
        long[] fullWaits = {1_000, 2_000, 4_000, 8_000, 8_000, 8_000}; // after failure 1, 2, 3... capped at 8s
        for (int failures = 1; failures <= fullWaits.length; failures++) {
            long full = fullWaits[failures - 1];
            for (int sample = 0; sample < 200; sample++) {
                long wait = policy.backoffAfter(failures).toMillis();
                assertTrue(wait >= full / 2 && wait <= full,
                        "after " + failures + " failure(s): " + wait + "ms is outside " + full / 2 + ".." + full);
            }
        }
    }

    @Test
    void manyFailuresNeverOverflowPastTheCap() {
        assertTrue(policy.backoffAfter(1_000).toMillis() <= 8_000);
    }

    @Test
    void aZeroInitialBackoffMeansRetryRightAway() {
        DeliveryPolicy noBackoff = new DeliveryPolicy(600, 3, Duration.ZERO, Duration.ZERO);
        assertEquals(Duration.ZERO, noBackoff.backoffAfter(3));
    }

    @Test
    void aQueuesOwnSettingsWinOverTheDefaults() {
        Queue onDefaults = Queue.builder().name("a").build();
        Queue ownSettings = Queue.builder().name("b").leaseSeconds(15).maxRetries(7).build();

        assertEquals(600, policy.leaseSecondsFor(onDefaults));
        assertEquals(3, policy.maxRetriesFor(onDefaults));
        assertEquals(15, policy.leaseSecondsFor(ownSettings));
        assertEquals(7, policy.maxRetriesFor(ownSettings));
    }

    @Test
    void defaultsThatNoQueueCouldStoreFailAtStartup() {
        assertThrows(IllegalStateException.class, () -> new DeliveryPolicy(4, 3, Duration.ofSeconds(1), Duration.ofSeconds(60)));
        assertThrows(IllegalStateException.class, () -> new DeliveryPolicy(600, 0, Duration.ofSeconds(1), Duration.ofSeconds(60)));
        assertThrows(IllegalStateException.class, () -> new DeliveryPolicy(600, 3, Duration.ofSeconds(10), Duration.ofSeconds(5)));
    }
}
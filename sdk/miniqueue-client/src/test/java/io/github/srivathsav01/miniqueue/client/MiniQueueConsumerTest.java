package io.github.srivathsav01.miniqueue.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

class MiniQueueConsumerTest {

    private StubBroker broker;
    private MiniQueueClient client;

    @BeforeEach
    void setUp() throws Exception {
        broker = new StubBroker();
        client = MiniQueueClient.builder(broker.url())
                .apiKey("mq_test-key-0123456789abcdefghijklmnopqrstuv")
                .retryPolicy(RetryPolicy.none())
                .build();
    }

    @AfterEach
    void tearDown() {
        broker.close();
    }

    private MiniQueueConsumer.Builder consumer(MessageHandler handler) {
        return MiniQueueConsumer.builder(client, "test-queue", handler);
    }

    @Test
    void acksEveryMessageTheHandlerProcesses() {
        broker.enqueue("a", "b", "c", "d", "e");
        Set<String> handled = ConcurrentHashMap.newKeySet();

        try (MiniQueueConsumer ignored = consumer(message -> handled.add(message.payload()))
                .concurrency(3)
                .build()
                .start()) {
            waitUntil(() -> broker.acked.size() == 5);
        }

        assertEquals(Set.of("a", "b", "c", "d", "e"), handled);
        assertTrue(broker.nacked.isEmpty());
    }

    @Test
    void nacksTheMessageWhenTheHandlerThrows() {
        broker.enqueue("good", "bad");

        try (MiniQueueConsumer ignored = consumer(message -> {
            if (message.payload().equals("bad")) {
                throw new IllegalStateException("simulated processing failure");
            }
        }).build().start()) {
            waitUntil(() -> broker.acked.size() == 1 && broker.nacked.size() == 1);
        }

        assertEquals("good", broker.payloadOf(broker.acked.get(0)));
        assertEquals("bad", broker.payloadOf(broker.nacked.get(0)));
    }

    @Test
    void closeStopsPollingPromptly() throws Exception {
        MiniQueueConsumer consumer = consumer(message -> { }).build().start();
        waitUntil(() -> broker.consumeCalls.get() > 0);

        long started = System.nanoTime();
        consumer.close();
        long closeMillis = (System.nanoTime() - started) / 1_000_000;

        int callsAtClose = broker.consumeCalls.get();
        Thread.sleep(200);

        assertFalse(consumer.isRunning());
        assertEquals(callsAtClose, broker.consumeCalls.get(), "no polling after close()");
        assertTrue(closeMillis < 1_000, "close() wakes sleeping workers instead of waiting them out");
    }

    @Test
    void closeIsIdempotentAndAClosedConsumerCannotRestart() {
        MiniQueueConsumer consumer = consumer(message -> { }).build().start();

        consumer.close();
        consumer.close(); // second close is a no-op

        assertThrows(IllegalStateException.class, consumer::start);
    }

    @Test
    void cannotStartTwice() {
        try (MiniQueueConsumer consumer = consumer(message -> { }).build().start()) {
            assertThrows(IllegalStateException.class, consumer::start);
        }
    }

    // ---------- heartbeats ----------

    @Test
    void heartbeatsWhileASlowHandlerRunsThenAcks() {
        broker.leaseSeconds = 3; // a heartbeat every second
        broker.enqueue("slow");

        try (MiniQueueConsumer ignored = consumer(message -> Thread.sleep(2_500)).build().start()) {
            waitUntil(() -> broker.acked.size() == 1);
        }

        UUID id = broker.acked.get(0);
        assertTrue(broker.heartbeats.stream().filter(id::equals).count() >= 2,
                "expected 2 heartbeats in 2.5s, got " + broker.heartbeats.size());
        assertTrue(broker.nacked.isEmpty());
    }

    @Test
    void aHandlerThatFinishesBeforeTheFirstTickSendsNoHeartbeat() {
        broker.leaseSeconds = 30; // first heartbeat would be due after 10s
        broker.enqueue("quick");

        try (MiniQueueConsumer ignored = consumer(message -> { }).build().start()) {
            waitUntil(() -> broker.acked.size() == 1);
        }

        assertEquals(0, broker.heartbeatCalls.get());
    }

    @Test
    void noHeartbeatsWhenTurnedOff() {
        broker.leaseSeconds = 3;
        broker.enqueue("slow");

        try (MiniQueueConsumer ignored = consumer(message -> Thread.sleep(1_500)).heartbeat(false).build().start()) {
            waitUntil(() -> broker.acked.size() == 1);
        }

        assertEquals(0, broker.heartbeatCalls.get());
    }

    @Test
    void noHeartbeatsWhenTheBrokerSendsNoLease() {
        broker.leaseSeconds = null; // a broker from before leases
        broker.enqueue("slow");

        try (MiniQueueConsumer ignored = consumer(message -> Thread.sleep(1_500)).build().start()) {
            waitUntil(() -> broker.acked.size() == 1);
        }

        assertEquals(0, broker.heartbeatCalls.get());
    }

    @Test
    void aLostLeaseInterruptsTheHandlerAndSkipsTheAckAndNack() {
        broker.leaseSeconds = 3;
        broker.heartbeatStatus = 409; // the message was redelivered to someone else
        broker.enqueue("lost");
        AtomicBoolean interrupted = new AtomicBoolean();
        Set<String> handled = ConcurrentHashMap.newKeySet();

        try (MiniQueueConsumer ignored = consumer(message -> {
            if (message.payload().equals("lost")) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    throw e;
                }
            }
            handled.add(message.payload());
        }).build().start()) {
            waitUntil(interrupted::get);

            // The worker recovers: its interrupt flag is cleared and it handles the next message
            broker.heartbeatStatus = 200;
            broker.enqueue("next");
            waitUntil(() -> broker.acked.size() == 1);
        }

        assertEquals("next", broker.payloadOf(broker.acked.get(0)));
        assertTrue(broker.nacked.isEmpty(), "a message that is no longer ours is not nacked either");
        assertEquals(Set.of("next"), handled);
    }

    @Test
    void aFailedHeartbeatIsRetriedOnTheNextTick() {
        broker.leaseSeconds = 3;
        broker.failingHeartbeats.set(1); // the first heartbeat gets a 500
        broker.enqueue("slow");

        try (MiniQueueConsumer ignored = consumer(message -> Thread.sleep(2_500)).build().start()) {
            waitUntil(() -> broker.acked.size() == 1);
        }

        assertTrue(broker.heartbeatCalls.get() >= 2, "the next tick tried again");
        assertEquals(1, broker.heartbeats.size(), "and that one renewed the lease");
        assertTrue(broker.nacked.isEmpty(), "a transient failure does not give the message up");
    }

    @Test
    void maxProcessingTimeGivesAStuckMessageUp() {
        broker.leaseSeconds = 3;
        broker.enqueue("stuck");
        AtomicBoolean interrupted = new AtomicBoolean();

        try (MiniQueueConsumer ignored = consumer(message -> {
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
        }).maxProcessingTime(Duration.ofMillis(500)).build().start()) {
            waitUntil(interrupted::get); // the first tick, after 1s, is past the limit
        }

        assertEquals(0, broker.heartbeats.size(), "no renewal once the limit has passed");
        assertTrue(broker.acked.isEmpty());
        assertTrue(broker.nacked.isEmpty());
    }

    @Test
    void maxProcessingTimeMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> consumer(message -> { }).maxProcessingTime(Duration.ZERO));
    }

    /** Polls a condition for up to 5 seconds, because the consumer works on its own threads. */
    private static void waitUntil(BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("interrupted while waiting");
            }
        }
        fail("condition not met within 5 seconds");
    }
}
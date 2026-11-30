package io.github.srivathsav01.miniqueue.client;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manual end-to-end check of heartbeats against a REAL, running broker.
 *
 * The queue gets a 5-second lease and the handler takes 8 seconds, so the message
 * outlives its lease unless the consumer renews it:
 *
 *   1. heartbeats on (the default): handled exactly once, and acked
 *   2. heartbeats off (the control): the broker takes the message back after its lease
 *      and the second worker handles it again. This proves step 1 passes because of the
 *      heartbeats, not because of timing luck. The control's handler takes 12 seconds:
 *      the scheduler runs every 5 seconds, so it reclaims an expired 5-second lease
 *      somewhere between 5 and 10 seconds, and an 8-second handler could sometimes ack
 *      just before that.
 *
 * Both runs use 2 workers, so a redelivered message has someone free to pick it up.
 * Takes about a minute. Run with the green arrow next to main() while the backend is
 * running; needs MINIQUEUE_ADMIN_KEY (see LiveSetup).
 */
public class LiveLeaseCheck {

    private static final int LEASE_SECONDS = 5;
    private static final long HANDLER_MILLIS = 8_000;
    private static final long CONTROL_HANDLER_MILLIS = 12_000;

    public static void main(String[] args) throws Exception {
        String baseUrl = args.length > 0 ? args[0] : "http://localhost:8080";
        String run = Long.toString(System.currentTimeMillis());
        String topic = "sdk.lease." + run;
        String queue = "sdk-lease-" + run;

        LiveSetup.createTopicAndQueue(baseUrl, topic, queue);
        MiniQueueClient admin = MiniQueueClient.builder(baseUrl).apiKey(LiveSetup.adminKey()).build();
        int lease = admin.updateQueueLease(queue, LEASE_SECONDS);
        check(lease == LEASE_SECONDS, "the queue's lease is " + LEASE_SECONDS + "s");

        String apiKey = LiveSetup.registerClient(baseUrl, "sdk-lease-" + run, "publish:" + topic, "consume:" + queue);
        MiniQueueClient client = MiniQueueClient.builder(baseUrl).apiKey(apiKey).build();

        // 1. With heartbeats: a 8s handler on a 5s lease, processed once
        Map<String, AtomicInteger> withHeartbeats = runSlowHandler(client, topic, queue, "with-heartbeats", true, HANDLER_MILLIS);
        int handled = withHeartbeats.get("with-heartbeats").get();
        System.out.println("   with heartbeats: handled " + handled + " time(s)");
        check(handled == 1, "with heartbeats, the 8s message was handled exactly once");
        check(client.consume(queue).isEmpty(), "and it was acked: nothing is left to consume");

        // 2. Control: same handler, heartbeats off
        Map<String, AtomicInteger> withoutHeartbeats = runSlowHandler(client, topic, queue, "without-heartbeats", false, CONTROL_HANDLER_MILLIS);
        int handledWithout = withoutHeartbeats.get("without-heartbeats").get();
        System.out.println("   without heartbeats: handled " + handledWithout + " time(s)");
        check(handledWithout >= 2, "without heartbeats, the broker redelivered it while the first handler was still working");

        System.out.println();
        // Each redelivered copy also runs past its lease, so the control message keeps coming back
        // until it uses up its retries and lands in the DLQ. The WARNING lines above, "Could not ack",
        // are the 409s: a late ack from a stalled consumer is rejected.
        System.out.println("ALL CHECKS PASSED. Open the dashboard's Dead Letter Queue: 'without-heartbeats'"
                + " from " + queue + " lands there once it uses up its retries, usually by the time this finishes.");
    }

    /** Publishes one message, runs a 2-worker consumer over it for 25 seconds, and counts the deliveries. */
    private static Map<String, AtomicInteger> runSlowHandler(MiniQueueClient client, String topic, String queue,
                                                             String payload, boolean heartbeats,
                                                             long handlerMillis) throws Exception {
        client.publish(topic, payload);
        Map<String, AtomicInteger> deliveries = new ConcurrentHashMap<>();
        deliveries.put(payload, new AtomicInteger());

        MessageHandler handler = message -> {
            int attempt = deliveries.computeIfAbsent(message.payload(), p -> new AtomicInteger()).incrementAndGet();
            System.out.println("   " + message.payload() + ": delivery " + attempt
                    + " (lease " + message.leaseSeconds() + "s), working for " + handlerMillis / 1000 + "s");
            Thread.sleep(handlerMillis);
        };

        try (MiniQueueConsumer ignored = MiniQueueConsumer.builder(client, queue, handler)
                .concurrency(2)
                .heartbeat(heartbeats)
                .pollInterval(Duration.ofMillis(100), Duration.ofMillis(500))
                .build()
                .start()) {
            // A redelivery happens within 10s of a claim (5s lease + up to 5s until the
            // scheduler runs), so 25s is enough to see it.
            Thread.sleep(25_000);
        }
        return deliveries;
    }

    private static void check(boolean condition, String what) {
        if (!condition) {
            throw new AssertionError("Check failed: " + what);
        }
        System.out.println("ok  " + what);
    }
}
package com.sri.miniqueue;

import com.sri.miniqueue.entity.Message;
import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.scheduler.MessageRetention;
import com.sri.miniqueue.scheduler.RedeliveryScheduler;
import com.sri.miniqueue.service.MessageService;
import com.sri.miniqueue.to.MessageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(properties = {
        // Park the background jobs; each test runs them by hand
        "miniqueue.redelivery.fixed-delay-ms=3600000",
        "miniqueue.retention.initial-delay-ms=3600000",
        "miniqueue.retention.acked=1d",
        "miniqueue.retention.dead=7d",
        "miniqueue.retention.batch-size=2" // tiny, so a test with 5 messages needs several batches
})
@Testcontainers
class RetentionIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private MessageService messageService;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private MessageRetention retention;

    @Autowired
    private RedeliveryScheduler scheduler;

    private String topic;
    private String queue;

    @BeforeEach
    void createTopicAndQueue() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        topic = "topic-" + suffix;
        queue = "queue-" + suffix;
        messageService.createTopic(topic);
        messageService.createQueue(queue, topic);
    }

    // ---------- helpers ----------

    private UUID publishAndConsume() {
        messageService.publishMessage(topic, "m");
        return messageService.consumeMessage(queue, "worker").getMessageId();
    }

    private UUID ackedAgo(Duration age) {
        UUID id = publishAndConsume();
        messageService.ackMessage(id, "worker");
        return settledAgo(id, age);
    }

    private UUID deadAgo(Duration age) {
        UUID id = publishAndConsume();
        messageService.nackMessage(id, "worker", false);
        return settledAgo(id, age);
    }

    private UUID settledAgo(UUID id, Duration age) {
        Message msg = reload(id);
        msg.setSettledAt(LocalDateTime.now().minus(age));
        messageRepository.save(msg);
        return id;
    }

    private Message reload(UUID id) {
        return messageRepository.findById(id).orElseThrow();
    }

    private boolean exists(UUID id) {
        return messageRepository.existsById(id);
    }

    // ---------- what gets deleted ----------

    @Test
    void ackedMessagesPastTheirRetentionAreDeletedAndRecentOnesKept() {
        UUID old = ackedAgo(Duration.ofDays(2));
        UUID recent = ackedAgo(Duration.ofHours(12));

        retention.purge();

        assertFalse(exists(old));
        assertTrue(exists(recent));
    }

    @Test
    void deadMessagesHaveTheirOwnLongerRetention() {
        UUID threeDays = deadAgo(Duration.ofDays(3));   // past the acked retention, inside the dead one
        UUID eightDays = deadAgo(Duration.ofDays(8));

        retention.purge();

        assertTrue(exists(threeDays), "dead messages are kept 7 days, not 1");
        assertFalse(exists(eightDays));
    }

    @Test
    void messagesStillInPlayAreNeverDeleted() {
        messageService.publishMessage(topic, "pending");
        UUID unacked = publishAndConsume();
        // Even with an ancient settled_at (impossible in practice), status protects them
        settledAgo(unacked, Duration.ofDays(365));

        retention.purge();

        assertTrue(exists(unacked));
        assertEquals(MessageStatus.UNACKED, reload(unacked).getStatus());
        assertEquals(2, messageService.getMessagesByQueue(queue, null, 10).items().size());
    }

    @Test
    void deletesInBatchesUntilNothingIsLeft() {
        List<UUID> old = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            old.add(ackedAgo(Duration.ofDays(2)));
        }

        MessageRetention.Result result = retention.purge(); // batch size 2: three batches

        assertTrue(result.acked() >= 5, "this run deleted all five: " + result);
        old.forEach(id -> assertFalse(exists(id)));
    }

    // ---------- the settled_at clock ----------

    @Test
    void ackAndEveryWayOfDeadLetteringSetTheSettledTimeAndReplayClearsIt() {
        UUID acked = publishAndConsume();
        messageService.ackMessage(acked, "worker");
        assertNotNull(reload(acked).getSettledAt(), "ack");

        UUID nacked = publishAndConsume();
        messageService.nackMessage(nacked, "worker", false);
        assertNotNull(reload(nacked).getSettledAt(), "nack without requeue");

        UUID expired = publishAndConsume();
        Message msg = reload(expired);
        msg.setRetryCount(2); // the default limit is 3: this expiry is the last attempt
        msg.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(1));
        messageRepository.save(msg);
        scheduler.redeliverExpiredLeases();
        assertEquals(MessageStatus.DEAD, reload(expired).getStatus());
        assertNotNull(reload(expired).getSettledAt(), "lease expiry on the last attempt");

        messageService.replayMessage(nacked);
        assertNull(reload(nacked).getSettledAt(), "a replayed message is back in play");
    }

    @Test
    void aSettledMessageWithoutASettledTimeIsStampedNotDeleted() {
        UUID id = ackedAgo(Duration.ofDays(30));
        Message msg = reload(id);
        msg.setSettledAt(null); // what an instance from before V12 leaves behind
        messageRepository.save(msg);

        retention.purge();

        assertTrue(exists(id), "kept: we don't know how old it is");
        assertTrue(reload(id).getSettledAt().isAfter(LocalDateTime.now().minusMinutes(1)),
                "counted from now, so it gets a full retention period");
    }

    @Test
    void zeroRetentionKeepsMessagesForever() {
        UUID old = ackedAgo(Duration.ofDays(400));
        MessageRetention keepForever = new MessageRetention(messageRepository, Duration.ZERO, Duration.ZERO, 2);

        assertEquals(new MessageRetention.Result(0, 0), keepForever.purge());
        assertTrue(exists(old));
    }
}
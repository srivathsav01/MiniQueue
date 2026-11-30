package com.sri.miniqueue;

import com.sri.miniqueue.entity.Message;
import com.sri.miniqueue.event.NewMessageEvent;
import com.sri.miniqueue.exception.CustomException;
import com.sri.miniqueue.exception.NoMessageAvailableException;
import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.scheduler.RedeliveryScheduler;
import com.sri.miniqueue.service.ClientService;
import com.sri.miniqueue.service.MessageService;
import com.sri.miniqueue.to.MessageStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {
        // Park the background jobs so they can't race the tests. Each test runs them by hand.
        "miniqueue.redelivery.fixed-delay-ms=3600000",
        "miniqueue.redelivery.max-retries=3",
        "miniqueue.redelivery.backoff-initial=1s",
        "miniqueue.redelivery.backoff-max=8s"
})
@AutoConfigureMockMvc
@Testcontainers
@RecordApplicationEvents
class RetryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private MessageService messageService;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private RedeliveryScheduler scheduler;

    @Autowired
    private ClientService clientService;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ApplicationEvents events;

    private String suffix;
    private String topic;
    private String queue;

    @BeforeEach
    void createTopicAndQueue() {
        suffix = UUID.randomUUID().toString().substring(0, 8);
        topic = "topic-" + suffix;
        queue = "queue-" + suffix;
        messageService.createTopic(topic);
        messageService.createQueue(queue, topic);
    }

    // ---------- helpers ----------

    private UUID publishAndConsume(String payload) {
        messageService.publishMessage(topic, payload);
        return messageService.consumeMessage(queue, "worker").getMessageId();
    }

    private Message reload(UUID id) {
        return messageRepository.findById(id).orElseThrow();
    }

    /** Moves the backoff into the past, as if the wait were over. Steadier and faster than sleeping. */
    private void endBackoff(UUID id) {
        Message msg = reload(id);
        msg.setAvailableAt(LocalDateTime.now().minusSeconds(1));
        messageRepository.save(msg);
    }

    private void setMaxRetries(Integer maxRetries) {
        Map<String, Integer> settings = new HashMap<>(); // Map.of rejects null
        settings.put("max_retries", maxRetries);
        messageService.updateQueue(queue, settings);
    }

    private long wakeUpsFor(UUID id) {
        return events.stream(NewMessageEvent.class)
                .filter(e -> id.equals(e.getMessage().getMessageId()))
                .count();
    }

    // ---------- backoff ----------

    @Test
    void aNackedMessageWaitsOutItsBackoff() {
        UUID id = publishAndConsume("flaky");
        LocalDateTime before = LocalDateTime.now();

        messageService.nackMessage(id, "worker", true); // first failure: 0.5s to 1s

        Message msg = reload(id);
        assertEquals(MessageStatus.PENDING, msg.getStatus());
        assertTrue(!msg.getAvailableAt().isBefore(before.plusNanos(500_000_000)), "waits at least half the backoff");
        assertTrue(!msg.getAvailableAt().isAfter(LocalDateTime.now().plusSeconds(1)), "and at most the full backoff");
        assertThrows(NoMessageAvailableException.class, () -> messageService.consumeMessage(queue, "worker"),
                "it can't be consumed during its backoff");
    }

    @Test
    void theSecondFailureWaitsLonger() {
        UUID id = publishAndConsume("flaky");
        messageService.nackMessage(id, "worker", true);
        endBackoff(id);
        messageService.consumeMessage(queue, "worker");
        LocalDateTime before = LocalDateTime.now();

        messageService.nackMessage(id, "worker", true); // second failure: 1s to 2s

        assertTrue(!reload(id).getAvailableAt().isBefore(before.plusSeconds(1)));
    }

    @Test
    void onceTheBackoffIsOverTheMessageIsConsumedAgain() {
        UUID id = publishAndConsume("flaky");
        messageService.nackMessage(id, "worker", true);

        endBackoff(id);

        assertEquals(id, messageService.consumeMessage(queue, "worker").getMessageId());
        assertNull(reload(id).getAvailableAt(), "consumed messages carry no backoff");
    }

    @Test
    void aWaitingMessageDoesNotBlockTheMessagesBehindIt() {
        UUID first = publishAndConsume("first");
        messageService.publishMessage(topic, "second");

        messageService.nackMessage(first, "worker", true);

        assertEquals("second", messageService.consumeMessage(queue, "worker").getPayload());
    }

    @Test
    void theReleaseJobWakesAConsumerOnlyForMessagesWhoseWaitIsOver() {
        UUID due = publishAndConsume("due");
        UUID waiting = publishAndConsume("waiting");
        events.clear(); // forget the publish wake-ups
        messageService.nackMessage(due, "worker", true);
        messageService.nackMessage(waiting, "worker", true);
        assertEquals(0, wakeUpsFor(due) + wakeUpsFor(waiting), "a nack with backoff wakes nobody");

        endBackoff(due);
        events.clear();
        scheduler.releaseDelayedMessages();

        assertNull(reload(due).getAvailableAt());
        assertEquals(1, wakeUpsFor(due));
        assertTrue(reload(waiting).getAvailableAt().isAfter(LocalDateTime.now()), "still waiting");
        assertEquals(0, wakeUpsFor(waiting));
    }

    @Test
    void leaseExpiryRedeliversWithoutBackoff() {
        UUID id = publishAndConsume("slow");
        Message msg = reload(id);
        msg.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(1));
        messageRepository.save(msg);

        scheduler.redeliverExpiredLeases();

        assertNull(reload(id).getAvailableAt(), "it already waited a whole lease");
        assertEquals(id, messageService.consumeMessage(queue, "worker").getMessageId());
    }

    // ---------- per-queue max retries ----------

    @Test
    void aQueueWithOneAttemptDeadLettersOnTheFirstFailure() {
        setMaxRetries(1);
        UUID id = publishAndConsume("payment");

        messageService.nackMessage(id, "worker", true);

        assertEquals(MessageStatus.DEAD, reload(id).getStatus());
    }

    @Test
    void aHigherQueueLimitAllowsMoreAttemptsThanTheDefault() {
        setMaxRetries(5); // the broker default in this test is 3
        UUID id = publishAndConsume("email");

        for (int failure = 1; failure <= 4; failure++) {
            messageService.nackMessage(id, "worker", true);
            assertEquals(MessageStatus.PENDING, reload(id).getStatus(), "still retrying after failure " + failure);
            endBackoff(id);
            messageService.consumeMessage(queue, "worker");
        }
        messageService.nackMessage(id, "worker", true);

        assertEquals(MessageStatus.DEAD, reload(id).getStatus());
        assertEquals(5, reload(id).getRetryCount());
    }

    @Test
    void leaseExpiryAlsoUsesTheQueuesLimit() {
        setMaxRetries(1);
        UUID id = publishAndConsume("slow");
        Message msg = reload(id);
        msg.setLeaseExpiresAt(LocalDateTime.now().minusSeconds(1));
        messageRepository.save(msg);

        scheduler.redeliverExpiredLeases();

        assertEquals(MessageStatus.DEAD, reload(id).getStatus());
    }

    @Test
    void nullResetsMaxRetriesToTheDefault() {
        setMaxRetries(1);
        setMaxRetries(null);
        UUID id = publishAndConsume("email");

        messageService.nackMessage(id, "worker", true);

        assertEquals(MessageStatus.PENDING, reload(id).getStatus(), "back on the default of 3");
    }

    @Test
    void queueSettingsAreValidatedAndOneBadValueChangesNothing() {
        assertThrows(CustomException.class, () -> setMaxRetries(0));
        assertThrows(CustomException.class, () -> setMaxRetries(101));
        assertThrows(CustomException.class, () -> messageService.updateQueue(queue, Map.of("retries", 5)));
        assertThrows(CustomException.class, () -> messageService.updateQueue(queue, Map.of()));

        assertThrows(CustomException.class,
                () -> messageService.updateQueue(queue, Map.of("lease_seconds", 15, "max_retries", 0)));
        messageService.publishMessage(topic, "check");
        assertEquals(600, messageService.consumeMessage(queue, "worker").getLeaseSeconds(),
                "the valid lease_seconds in the rejected request was not saved either");
    }

    // ---------- over HTTP ----------

    @Test
    void patchChangesOnlyTheFieldsSent() throws Exception {
        String admin = clientService.createClient("admin-" + suffix, List.of("admin")).getApiKey();
        String url = "/api/v1/queues/" + queue;

        mvc.perform(patch(url).header(AUTHORIZATION, "Bearer " + admin)
                        .contentType(APPLICATION_JSON).content("{\"lease_seconds\": 30}"))
                .andExpect(status().isOk());

        mvc.perform(patch(url).header(AUTHORIZATION, "Bearer " + admin)
                        .contentType(APPLICATION_JSON).content("{\"max_retries\": 5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.response_body.max_retries").value(5))
                .andExpect(jsonPath("$.response_body.effective_max_retries").value(5))
                .andExpect(jsonPath("$.response_body.effective_lease_seconds").value(30)); // untouched

        mvc.perform(patch(url).header(AUTHORIZATION, "Bearer " + admin)
                        .contentType(APPLICATION_JSON).content("{\"max_retries\": null, \"lease_seconds\": null}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.response_body.effective_max_retries").value(3))
                .andExpect(jsonPath("$.response_body.effective_lease_seconds").value(600));

        mvc.perform(patch(url).header(AUTHORIZATION, "Bearer " + admin)
                        .contentType(APPLICATION_JSON).content("{\"maxRetries\": 5}"))
                .andExpect(status().isBadRequest()); // a typo is an error, not a silent no-op

        mvc.perform(patch(url).header(AUTHORIZATION, "Bearer " + admin)
                        .contentType(APPLICATION_JSON).content("[5]"))
                .andExpect(status().isBadRequest());
    }
}
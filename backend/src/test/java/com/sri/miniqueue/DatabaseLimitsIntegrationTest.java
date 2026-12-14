package com.sri.miniqueue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.service.ClientService;
import com.sri.miniqueue.service.MessageService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Runs with the real settings from application.yaml (no overrides), so a typo or a quoting
 * mistake in the timeouts fails here instead of silently leaving production unprotected.
 */
@SpringBootTest(properties = "miniqueue.redelivery.fixed-delay-ms=3600000")
@AutoConfigureMockMvc
@Testcontainers
class DatabaseLimitsIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private MessageService messageService;

    @Autowired
    private MessageRepository messageRepository;

    @Autowired
    private ClientService clientService;

    @Autowired
    private PlatformTransactionManager txManager;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Test
    void everyConnectionCarriesTheTimeouts() {
        // PostgreSQL shows each value in the largest unit that fits: 60s is "1min"
        assertEquals("10s", jdbc.queryForObject("SHOW statement_timeout", String.class));
        assertEquals("5s", jdbc.queryForObject("SHOW lock_timeout", String.class));
        assertEquals("1min", jdbc.queryForObject("SHOW idle_in_transaction_session_timeout", String.class));
    }

    @Test
    void aRequestThatWaitsTooLongForARowLockGets503AndCanRetry() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String topic = "topic-" + suffix;
        String queue = "queue-" + suffix;
        messageService.createTopic(topic);
        messageService.createQueue(queue, topic);
        String key = clientService.createClient("worker-" + suffix, List.of("consume:" + queue)).getApiKey();
        messageService.publishMessage(topic, "locked");

        String consumed = mvc.perform(post("/api/v1/queues/" + queue + "/consume").header(AUTHORIZATION, "Bearer " + key))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        UUID id = UUID.fromString(json.readTree(consumed).path("response_body").path("message_id").asText());

        // Another transaction holds the message's row lock, the one ack needs, and doesn't let go
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            Future<?> lockHolder = holder.submit(() -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                messageRepository.findByIdForUpdate(id).orElseThrow();
                locked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(locked.await(10, TimeUnit.SECONDS));

            long started = System.nanoTime();
            mvc.perform(post("/api/v1/messages/" + id + "/ack").header(AUTHORIZATION, "Bearer " + key))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string("Retry-After", "1"));
            long waitedMillis = (System.nanoTime() - started) / 1_000_000;
            assertTrue(waitedMillis >= 4_000 && waitedMillis < 9_000,
                    "gave up after about lock_timeout (5s), not instantly and not never: " + waitedMillis + "ms");

            release.countDown();
            lockHolder.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            holder.shutdownNow();
        }

        // Once the lock is free, the same request succeeds: the 503 was a "try again", not a failure
        mvc.perform(post("/api/v1/messages/" + id + "/ack").header(AUTHORIZATION, "Bearer " + key))
                .andExpect(status().isOk());
    }
}
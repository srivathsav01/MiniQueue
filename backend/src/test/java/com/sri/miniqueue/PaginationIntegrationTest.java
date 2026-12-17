package com.sri.miniqueue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sri.miniqueue.dto.DlqMessageResponse;
import com.sri.miniqueue.dto.MessageResponse;
import com.sri.miniqueue.exception.CustomException;
import com.sri.miniqueue.exception.ResourceNotFoundException;
import com.sri.miniqueue.pagination.PageResponse;
import com.sri.miniqueue.service.ClientService;
import com.sri.miniqueue.service.DashboardService;
import com.sri.miniqueue.service.MessageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.http.HttpHeaders.AUTHORIZATION;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "miniqueue.redelivery.fixed-delay-ms=3600000")
@AutoConfigureMockMvc
@Testcontainers
class PaginationIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private MessageService messageService;

    @Autowired
    private DashboardService dashboardService;

    @Autowired
    private ClientService clientService;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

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

    private void publish(int count, String prefix) {
        for (int i = 0; i < count; i++) {
            messageService.publishMessage(topic, prefix + i);
        }
    }

    /** Follows next_cursor until the last page; returns every message id in the order received. */
    private List<UUID> readAllPages(int limit, List<Integer> pageSizes) {
        List<UUID> ids = new ArrayList<>();
        String cursor = null;
        do {
            PageResponse<MessageResponse> page = messageService.getMessagesByQueue(queue, cursor, limit);
            pageSizes.add(page.items().size());
            page.items().forEach(m -> ids.add(m.getMessageId()));
            cursor = page.nextCursor();
        } while (cursor != null);
        return ids;
    }

    @Test
    void pagesCoverEveryMessageOnceNewestFirst() {
        publish(7, "m");

        List<Integer> pageSizes = new ArrayList<>();
        List<UUID> ids = readAllPages(3, pageSizes);

        assertEquals(List.of(3, 3, 1), pageSizes);
        assertEquals(7, new HashSet<>(ids).size(), "no message repeated, none missing");

        // Newest first: each message was published no later than the one before it
        List<MessageResponse> all = messageService.getMessagesByQueue(queue, null, 200).items();
        for (int i = 1; i < all.size(); i++) {
            assertTrue(!all.get(i).getPublishedAt().isAfter(all.get(i - 1).getPublishedAt()));
        }
        assertEquals("m6", all.get(0).getPayload(), "the newest message comes first");
    }

    @Test
    void aFullLastPageHasNoNextCursor() {
        publish(4, "m");

        PageResponse<MessageResponse> first = messageService.getMessagesByQueue(queue, null, 2);
        PageResponse<MessageResponse> second = messageService.getMessagesByQueue(queue, first.nextCursor(), 2);

        assertNotNull(first.nextCursor());
        assertEquals(2, second.items().size());
        assertNull(second.nextCursor(), "exactly 4 messages: no empty third page");
    }

    @Test
    void messagesPublishedWhileReadingDoNotShiftThePages() {
        publish(6, "old");
        PageResponse<MessageResponse> first = messageService.getMessagesByQueue(queue, null, 3);

        publish(2, "new"); // with LIMIT/OFFSET, these would push old3..5 down and repeat one of them

        PageResponse<MessageResponse> second = messageService.getMessagesByQueue(queue, first.nextCursor(), 3);
        List<String> payloads = second.items().stream().map(MessageResponse::getPayload).toList();
        assertEquals(List.of("old2", "old1", "old0"), payloads);
        assertNull(second.nextCursor());
    }

    @Test
    void theDlqPagesTheSameWay() {
        publish(3, "dead");
        for (int i = 0; i < 3; i++) {
            UUID id = messageService.consumeMessage(queue, "worker").getMessageId();
            messageService.nackMessage(id, "worker", false); // straight to the DLQ
        }

        // Other test classes' dead messages may share this database: only count this queue's
        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        do {
            PageResponse<DlqMessageResponse> page = dashboardService.getDeadLetterMessages(cursor, 2);
            assertTrue(page.items().size() <= 2);
            page.items().stream().filter(m -> queue.equals(m.getQueueName())).forEach(m -> seen.add(m.getMessageId()));
            cursor = page.nextCursor();
        } while (cursor != null);

        assertEquals(3, new HashSet<>(seen).size());
    }

    @Test
    void badPagingInputIsRejected() {
        assertThrows(CustomException.class, () -> messageService.getMessagesByQueue(queue, null, 0));
        assertThrows(CustomException.class, () -> messageService.getMessagesByQueue(queue, null, 201));
        assertThrows(CustomException.class, () -> messageService.getMessagesByQueue(queue, "not-a-cursor", 10));
        assertThrows(ResourceNotFoundException.class, () -> messageService.getMessagesByQueue("no-such-queue", null, 10));
    }

    @Test
    void overHttpTheBodyIsAPage() throws Exception {
        publish(3, "m");
        String admin = clientService.createClient("admin-" + suffix, List.of("admin")).getApiKey();

        String body = mvc.perform(get("/api/v1/queues/" + queue + "/messages?limit=2").header(AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode page = json.readTree(body).path("response_body");
        assertEquals(2, page.path("items").size());
        String next = page.path("next_cursor").asText();

        String last = mvc.perform(get("/api/v1/queues/" + queue + "/messages?limit=2&cursor=" + next)
                        .header(AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode lastPage = json.readTree(last).path("response_body");
        assertEquals(1, lastPage.path("items").size());
        assertTrue(lastPage.path("next_cursor").isNull());

        mvc.perform(get("/api/v1/queues/" + queue + "/messages?limit=500").header(AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/api/v1/dashboard/dlq?cursor=garbage").header(AUTHORIZATION, "Bearer " + admin))
                .andExpect(status().isBadRequest());
    }
}
package com.sri.miniqueue.controller;

import com.sri.miniqueue.dto.*;
import com.sri.miniqueue.mapper.QueueMapper;
import com.sri.miniqueue.mapper.ResponseBuilder;
import com.sri.miniqueue.security.ClientPrincipal;
import com.sri.miniqueue.service.MessageService;
import com.sri.miniqueue.utils.APIConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.sri.miniqueue.exception.CustomException;
import com.sri.miniqueue.pagination.PageCursor;
import com.sri.miniqueue.pagination.PageResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequiredArgsConstructor
@RequestMapping(APIConstants.QUEUES)
public class QueueController {

    private final MessageService messageService;

    private final QueueMapper queueMapper;

    // POST /api/v1/queues
    @PostMapping
    public Response<QueueResponse> createQueue(@RequestBody CreateQueueRequest request) {
        return ResponseBuilder.createSuccessData(queueMapper.toResponse(messageService.createQueue(request.getName(), request.getTopicName())));
    }

    // GET /api/v1/queues
    @GetMapping
    public Response<List<QueueResponse>> getAllQueues() {
        return ResponseBuilder.createSuccessData(messageService.getAllQueues());
    }

    // GET /api/v1/queues/{queueName}/messages?limit=50&cursor=...
    // Newest first, one page at a time; pass the response's next_cursor back for the next page.
    @GetMapping("/{queueName}" + APIConstants.MESSAGES)
    public Response<PageResponse<MessageResponse>> getMessagesByQueue(
            @PathVariable String queueName,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "" + PageCursor.DEFAULT_LIMIT) int limit) {
        return ResponseBuilder.createSuccessData(messageService.getMessagesByQueue(queueName, cursor, limit));
    }

    // POST /api/v1/queues/{queueName}/consume   (no body)
    // The consumer is whoever owns the API key, not whatever the request claims.
    @PostMapping("/{queueName}/consume")
    public Response<ConsumeResponse> consumeMessage(@PathVariable String queueName,
                                                    @AuthenticationPrincipal ClientPrincipal client,
                                                    @RequestHeader(value = APIConstants.INSTANCE_HEADER, required = false) String instance) {
        return ResponseBuilder.createSuccessData(messageService.consumeMessage(queueName, client.consumerId(instance)));
    }

    // PATCH /api/v1/queues/{queueName}   { "lease_seconds": 15, "max_retries": 5 }
    // Only the fields sent change; null resets one to the broker default. Read as raw JSON so a
    // missing field ("don't change it") differs from an explicit null ("reset").
    @PatchMapping("/{queueName}")
    public Response<QueueResponse> updateQueue(@PathVariable String queueName, @RequestBody JsonNode body) {
        if (!body.isObject()) {
            throw new CustomException("The body must be a JSON object, e.g. { \"max_retries\": 5 }");
        }
        Map<String, Integer> settings = new LinkedHashMap<>(); // allows null values: null means reset
        body.fields().forEachRemaining(field -> {
            JsonNode value = field.getValue();
            if (!value.isNull() && !value.isInt()) {
                throw new CustomException(field.getKey() + " must be a whole number, or null");
            }
            settings.put(field.getKey(), value.isNull() ? null : value.intValue());
        });
        // The service rejects unknown fields and out-of-range values, and an empty body
        return ResponseBuilder.createSuccessData(queueMapper.toResponse(
                messageService.updateQueue(queueName, settings)));
    }
}
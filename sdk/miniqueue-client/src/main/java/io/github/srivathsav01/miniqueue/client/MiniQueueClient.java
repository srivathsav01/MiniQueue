package io.github.srivathsav01.miniqueue.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Plain-Java client for the MiniQueue broker.
 *
 * <pre>{@code
 * MiniQueueClient client = MiniQueueClient.builder("http://localhost:8080")
 *         .apiKey(System.getenv("MINIQUEUE_API_KEY"))
 *         .build();
 *
 * client.publish("order.placed", "{\"orderId\": 42}");
 *
 * client.consume("email-queue").ifPresent(message -> {
 *     sendEmail(message.payload());
 *     client.ack(message.id());
 * });
 * }</pre>
 *
 * Thread-safe: create one instance per broker and share it. It holds a pooled HTTP
 * client, so creating one per request wastes connections.
 * A retry can repeat work the broker already did if only the response was lost. Publish
 * is protected by its idempotency key, so the broker answers the retry with the original
 * message ids instead of storing a copy. A retried ack may come back as a 409 Conflict
 * because the first attempt already acked it, which is expected under at-least-once delivery.
 */
public final class MiniQueueClient {

    /** Every broker endpoint lives under this version prefix. */
    private static final String API = "/api/v1";

    static final String USER_AGENT = "miniqueue-java-client/0.1.0";

    /** Optional header that tells replicas of the same client apart. */
    static final String INSTANCE_HEADER = "MiniQueue-Instance";

    /** Makes a publish safe to repeat: the broker stores at most one message per key. */
    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    private final String baseUrl;
    // Never logged and never put in an exception message: anyone who sees it can act as this client.
    private final String apiKey;
    private final String instanceId;
    private final Duration requestTimeout;
    private final RetryPolicy retryPolicy;
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();

    private MiniQueueClient(Builder builder) {
        this.baseUrl = builder.baseUrl;
        this.apiKey = builder.apiKey;
        this.instanceId = builder.instanceId;
        this.requestTimeout = builder.requestTimeout;
        this.retryPolicy = builder.retryPolicy;
        this.http = HttpClient.newBuilder()
                .connectTimeout(builder.connectTimeout)
                .build();
    }

    /** @param baseUrl the broker's root URL, for example {@code http://localhost:8080} */
    public static Builder builder(String baseUrl) {
        return new Builder(baseUrl);
    }

    /**
     * Publishes a message to a topic. The broker copies it into every queue bound to
     * that topic, atomically: either every queue gets it or none do.
     *
     * Safe to retry: each call generates one idempotency key and sends the same key on every
     * retry, so a retry after a lost response never stores a second copy.
     *
     * @throws MiniQueueException.NotFound   if the topic does not exist
     * @throws MiniQueueException.BadRequest if no queue is bound to the topic
     */
    public PublishResult publish(String topic, String payload) {
        return publish(topic, payload, UUID.randomUUID().toString());
    }

    /**
     * Publishes with your own idempotency key, for deduplication across calls: if your
     * service crashes after publishing and sends the same event again on restart, use a key
     * derived from the event (an order id, say) and the broker stores it only once.
     *
     * The broker remembers a key for at least 24 hours, per API key. Reusing a key for a
     * different topic or payload is rejected with {@link MiniQueueException.Conflict}.
     *
     * @param idempotencyKey 1 to 200 characters from A-Z, a-z, 0-9, '.', '_', ':' and '-'
     */
    public PublishResult publish(String topic, String payload, String idempotencyKey) {
        requireText(topic, "topic");
        Objects.requireNonNull(payload, "payload");
        requireText(idempotencyKey, "idempotencyKey");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("payload", payload);
        // Built once, outside the retry loop: every retry resends this exact request, key included.
        HttpRequest request = jsonPost(API + "/topics/" + pathSegment(topic) + "/messages", body)
                .header(IDEMPOTENCY_HEADER, idempotencyKey)
                .build();
        return toPublishResult(readTree(send(request)).path("response_body"));
    }

    /**
     * Claims the oldest available message in a queue for this consumer.
     *
     * Returns empty when nothing is claimable right now. That is a normal result, not an
     * error: either the queue is empty, or every remaining message is momentarily held
     * by other consumers. Poll again later.
     *
     * The broker records the claim under this client's identity (the name its API key
     * was registered with, plus the instance id if one is set). The message must be acked
     * or nacked by the same client and instance before its lease runs out (see
     * {@link ReceivedMessage#leaseSeconds()} and {@link #heartbeat(UUID)}), otherwise the
     * broker redelivers it.
     *
     * @throws MiniQueueException.NotFound  if the queue does not exist
     * @throws MiniQueueException.Forbidden if this key has no consume scope for the queue
     */
    public Optional<ReceivedMessage> consume(String queue) {
        requireText(queue, "queue");

        HttpResponse<String> response = send(postWithoutBody(API + "/queues/" + pathSegment(queue) + "/consume"));

        if (response.statusCode() == 204) {
            return Optional.empty();
        }
        return Optional.of(toReceivedMessage(readTree(response).path("response_body")));
    }

    /**
     * Confirms the message was processed. The broker marks it ACKED and never delivers
     * it again.
     *
     * @throws MiniQueueException.Conflict if the message is no longer UNACKED, or now
     *                                     belongs to another consumer (its lease ran out
     *                                     and it was redelivered)
     * @throws MiniQueueException.NotFound if no message has this id
     */
    public void ack(UUID messageId) {
        Objects.requireNonNull(messageId, "messageId");

        send(postWithoutBody(API + "/messages/" + messageId + "/ack"));
    }

    /**
     * Rejects the message.
     *
     * @param requeue true puts it back to PENDING for another attempt; false moves it
     *                straight to the dead-letter queue
     * @throws MiniQueueException.Conflict if the message is no longer UNACKED, or now
     *                                     belongs to another consumer
     * @throws MiniQueueException.NotFound if no message has this id
     */
    public void nack(UUID messageId, boolean requeue) {
        Objects.requireNonNull(messageId, "messageId");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("requeue", requeue);
        send(post(API + "/messages/" + messageId + "/nack", body));
    }

    /**
     * Tells the broker you are still working on the message: renews its lease for the
     * queue's full lease length, counted from now. {@link MiniQueueConsumer} does this for
     * you; call it yourself only when you consume by hand and processing can take longer
     * than {@link ReceivedMessage#leaseSeconds()}.
     *
     * @return the lease length in seconds, so you know when the next heartbeat is due
     * @throws MiniQueueException.Conflict if the message is no longer yours: it was acked,
     *                                     or the lease ran out and it was redelivered. Stop
     *                                     working on it; your ack would be rejected too
     * @throws MiniQueueException.NotFound if no message has this id
     */
    public int heartbeat(UUID messageId) {
        Objects.requireNonNull(messageId, "messageId");
        return toLeaseSeconds(send(heartbeatRequest(messageId, requestTimeout)));
    }

    /**
     * One heartbeat attempt with its own timeout and no retries, for the consumer's
     * heartbeat timer: its next tick is the retry, and a heartbeat that waits through
     * retries and long timeouts could arrive after the lease has already run out.
     */
    int heartbeatOnce(UUID messageId, Duration timeout) {
        return toLeaseSeconds(sendOnce(heartbeatRequest(messageId, timeout)));
    }

    private HttpRequest heartbeatRequest(UUID messageId, Duration timeout) {
        return newRequest(API + "/messages/" + messageId + "/heartbeat")
                .timeout(timeout)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
    }

    private int toLeaseSeconds(HttpResponse<String> response) {
        JsonNode lease = readTree(response).path("response_body").path("lease_seconds");
        if (!lease.isInt()) {
            throw new MiniQueueException("Unexpected heartbeat response from MiniQueue: " + response.body(),
                    response.statusCode(), null);
        }
        return lease.intValue();
    }

    /**
     * Sets how long a consumer may hold a message from this queue without a heartbeat.
     * Needs an {@code admin} key. Short leases (15 to 60 seconds) bring a crashed
     * consumer's messages back quickly, but every consumer must then heartbeat.
     *
     * @param leaseSeconds 5 to 43200, or {@code null} to go back to the broker's default
     * @return the lease consumers of this queue now get, in seconds
     * @throws MiniQueueException.BadRequest if the value is out of range
     * @throws MiniQueueException.Forbidden  if this key is not an admin key
     * @throws MiniQueueException.NotFound   if the queue does not exist
     */
    public int updateQueueLease(String queue, Integer leaseSeconds) {
        return patchQueue(queue, "lease_seconds", leaseSeconds);
    }

    /**
     * Sets how many failed attempts a message of this queue gets before it goes to the
     * dead-letter queue. Every nack with requeue, and every lease that runs out, is a failed
     * attempt. Needs an {@code admin} key.
     *
     * @param maxRetries 1 to 100, or {@code null} to go back to the broker's default
     * @return the limit that now applies to this queue
     * @throws MiniQueueException.BadRequest if the value is out of range
     * @throws MiniQueueException.Forbidden  if this key is not an admin key
     * @throws MiniQueueException.NotFound   if the queue does not exist
     */
    public int updateQueueMaxRetries(String queue, Integer maxRetries) {
        return patchQueue(queue, "max_retries", maxRetries);
    }

    /** Changes one queue setting and returns the value now in effect for it. */
    private int patchQueue(String queue, String setting, Integer value) {
        requireText(queue, "queue");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put(setting, value); // an explicit null resets, so the key is always sent
        HttpRequest request = newRequest(API + "/queues/" + pathSegment(queue))
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8))
                .build();
        JsonNode queueNode = readTree(send(request)).path("response_body");
        JsonNode effective = queueNode.path("effective_" + setting);
        if (effective.isInt()) {
            return effective.intValue();
        }
        // Brokers without effective_* fields: echo the value that was set
        return queueNode.path(setting).asInt(value == null ? 0 : value);
    }

    // ---------------------------------------------------------------------------------
    // HTTP plumbing
    // ---------------------------------------------------------------------------------

    private HttpRequest post(String path, Map<String, Object> body) {
        return jsonPost(path, body).build();
    }

    private HttpRequest.Builder jsonPost(String path, Map<String, Object> body) {
        return newRequest(path)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(toJson(body), StandardCharsets.UTF_8));
    }

    private String toJson(Map<String, Object> body) {
        try {
            return json.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            // Only strings, numbers, booleans and nulls go in here, so this cannot really happen.
            throw new IllegalStateException("Could not serialise request body", e);
        }
    }

    private HttpRequest postWithoutBody(String path) {
        return newRequest(path).POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    private HttpRequest.Builder newRequest(String pathAndQuery) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery))
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("User-Agent", USER_AGENT)
                .header("Authorization", "Bearer " + apiKey);
        if (instanceId != null) {
            request.header(INSTANCE_HEADER, instanceId);
        }
        return request;
    }

    /**
     * Sends the request, retrying retryable failures per the RetryPolicy. HttpRequest is
     * immutable and its body publisher can be replayed, so the same object is resent.
     *
     * A retry can repeat work the broker already did if only the response was lost: a
     * retried publish may store a second copy, and a retried ack may come back as a 409
     * Conflict because the first attempt already acked it. Both are expected under
     * at-least-once delivery.
     */
    private HttpResponse<String> send(HttpRequest request) {
        return retryPolicy.execute(() -> sendOnce(request));
    }

    /** One HTTP call; turns every non-2xx response into the matching exception. */
    private HttpResponse<String> sendOnce(HttpRequest request) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // Covers connection refused, DNS failures and timeouts (HttpTimeoutException is an IOException).
            throw new MiniQueueException.ConnectionFailed(
                    "Could not reach MiniQueue at " + baseUrl + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            // Restore the flag so the caller's thread still knows it was interrupted.
            Thread.currentThread().interrupt();
            throw new MiniQueueException("Interrupted while calling MiniQueue", 0, e);
        }

        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return response;
        }

        String message = errorMessage(status, response.body());
        throw switch (status) {
            case 400 -> new MiniQueueException.BadRequest(message);
            case 401 -> new MiniQueueException.Unauthorized(message);
            case 403 -> new MiniQueueException.Forbidden(message);
            case 404 -> new MiniQueueException.NotFound(message);
            case 409 -> new MiniQueueException.Conflict(message);
            case 413 -> new MiniQueueException.PayloadTooLarge(message);
            default -> status >= 500
                    ? new MiniQueueException.ServerError(message, status)
                    : new MiniQueueException(message, status, null);
        };
    }

    /** Uses the broker's own error message from the response envelope when there is one. */
    private String errorMessage(int status, String body) {
        if (body != null && !body.isBlank()) {
            try {
                String brokerMessage = json.readTree(body).path("message").asText(null);
                if (brokerMessage != null && !brokerMessage.isBlank()) {
                    return "HTTP " + status + ": " + brokerMessage;
                }
            } catch (IOException ignored) {
                // Not JSON (a proxy error page, for example). Fall back to the raw text below.
            }
            String raw = body.length() > 200 ? body.substring(0, 200) + "..." : body;
            return "HTTP " + status + ": " + raw;
        }
        return "HTTP " + status;
    }

    private JsonNode readTree(HttpResponse<String> response) {
        try {
            return json.readTree(response.body());
        } catch (IOException e) {
            throw new MiniQueueException(
                    "Unexpected non-JSON response from MiniQueue", response.statusCode(), e);
        }
    }

    /**
     * Maps fields by hand instead of using Jackson annotations, so the public record stays
     * free of serialisation details and no extra date/time module is needed.
     */
    private ReceivedMessage toReceivedMessage(JsonNode node) {
        try {
            String publishedAt = node.path("published_at").asText(null);
            JsonNode lease = node.path("lease_seconds");
            return new ReceivedMessage(
                    UUID.fromString(node.path("message_id").asText()),
                    node.path("queue_name").asText(null),
                    node.path("payload").asText(null),
                    publishedAt == null ? null : LocalDateTime.parse(publishedAt),
                    lease.isInt() ? lease.intValue() : null); // absent on brokers that predate leases
        } catch (RuntimeException e) {
            throw new MiniQueueException("Unexpected consume response from MiniQueue: " + node, 200, e);
        }
    }

    private PublishResult toPublishResult(JsonNode node) {
        try {
            List<UUID> ids = new ArrayList<>();
            node.path("message_ids").forEach(id -> ids.add(UUID.fromString(id.asText())));
            return new PublishResult(ids, node.path("duplicate").asBoolean(false));
        } catch (RuntimeException e) {
            throw new MiniQueueException("Unexpected publish response from MiniQueue: " + node, 200, e);
        }
    }

    /**
     * Encodes a topic or queue name for use as one URL path segment. URLEncoder is meant
     * for query strings and turns a space into '+', which in a path is a literal plus,
     * so spaces are re-encoded as %20. The broker rejects such names anyway; this only
     * guarantees the request reaches it and gets a clean 400 instead of a wrong URL.
     */
    private static String pathSegment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    // ---------------------------------------------------------------------------------
    // Builder
    // ---------------------------------------------------------------------------------

    public static final class Builder {

        private final String baseUrl;
        private String apiKey;
        private String instanceId;
        private Duration connectTimeout = Duration.ofSeconds(5);
        private Duration requestTimeout = Duration.ofSeconds(10);
        private RetryPolicy retryPolicy = RetryPolicy.defaults();

        private Builder(String baseUrl) {
            requireText(baseUrl, "baseUrl");
            if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                throw new IllegalArgumentException("baseUrl must start with http:// or https://");
            }
            // Strip trailing slashes so "http://host/" + "/messages" never becomes "//messages".
            this.baseUrl = baseUrl.replaceAll("/+$", "");
        }

        /**
         * The API key this client authenticates with (required). An admin creates it with
         * {@code POST /api/v1/clients}; its scopes decide which topics this client may publish
         * to and which queues it may consume from. Load it from the environment or a secret
         * store, never from source code.
         */
        public Builder apiKey(String apiKey) {
            this.apiKey = requireText(apiKey, "apiKey").trim();
            return this;
        }

        /**
         * Optional. Tells replicas of the same client apart, e.g. a pod or host name. Set it
         * when several instances share one API key and consume: the broker then rejects a late
         * ack from instance A after the message was redelivered to instance B. Must follow the
         * broker's name rules (a-z, 0-9, '.', '_', '-').
         */
        public Builder instanceId(String instanceId) {
            this.instanceId = requireText(instanceId, "instanceId").trim();
            return this;
        }

        /** How long to wait to open a TCP connection. Default 5 seconds. */
        public Builder connectTimeout(Duration timeout) {
            this.connectTimeout = requirePositive(timeout, "connectTimeout");
            return this;
        }

        /** How long to wait for a full response once connected. Default 10 seconds. */
        public Builder requestTimeout(Duration timeout) {
            this.requestTimeout = requirePositive(timeout, "requestTimeout");
            return this;
        }

        /** How failed calls are retried. Default {@link RetryPolicy#defaults()}; use {@link RetryPolicy#none()} to disable. */
        public Builder retryPolicy(RetryPolicy policy) {
            this.retryPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        public MiniQueueClient build() {
            if (apiKey == null) {
                throw new IllegalStateException("apiKey is required: every MiniQueue call is authenticated");
            }
            return new MiniQueueClient(this);
        }

        private static Duration requirePositive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isNegative() || value.isZero()) {
                throw new IllegalArgumentException(name + " must be positive");
            }
            return value;
        }
    }
}
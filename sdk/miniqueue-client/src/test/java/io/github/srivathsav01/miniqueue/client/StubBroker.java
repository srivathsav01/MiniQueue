package io.github.srivathsav01.miniqueue.client;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A minimal in-memory imitation of the broker's consumer endpoints, for testing the
 * consumer loop without Docker or a database. It hands out queued payloads, answers 204
 * when empty, and records every ack, nack and heartbeat.
 */
final class StubBroker implements AutoCloseable {

    final List<UUID> acked = new CopyOnWriteArrayList<>();
    final List<UUID> nacked = new CopyOnWriteArrayList<>();
    final List<UUID> heartbeats = new CopyOnWriteArrayList<>(); // successful ones only
    final AtomicInteger heartbeatCalls = new AtomicInteger();   // every attempt, failed or not
    final AtomicInteger consumeCalls = new AtomicInteger();

    /** Lease sent with each consumed message. Null leaves the field out, like a pre-lease broker. */
    volatile Integer leaseSeconds;

    /** 200 renews the lease. 409 means "no longer yours", as after a redelivery. */
    volatile int heartbeatStatus = 200;

    /** This many heartbeats fail with a 500 before the next one gets heartbeatStatus. */
    final AtomicInteger failingHeartbeats = new AtomicInteger();

    private final ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<>();
    private final Map<UUID, String> delivered = new ConcurrentHashMap<>();
    private final ObjectMapper json = new ObjectMapper();
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final HttpServer server;

    StubBroker() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor); // serve concurrent consumers in parallel, like the real broker

        // Paths carry the queue name or message id, so match on prefixes and suffixes.
        server.createContext("/api/v1/queues/", exchange -> {
            if (!exchange.getRequestURI().getPath().endsWith("/consume")) {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
                return;
            }
            consumeCalls.incrementAndGet();
            String payload = pending.poll();
            if (payload == null) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            UUID id = UUID.randomUUID();
            delivered.put(id, payload);
            Map<String, Object> message = new LinkedHashMap<>(); // Map.of rejects a null lease
            message.put("message_id", id.toString());
            message.put("queue_name", "test-queue");
            message.put("payload", payload);
            message.put("published_at", "2026-10-19T10:00:00");
            Integer lease = leaseSeconds;
            if (lease != null) {
                message.put("lease_seconds", lease);
            }
            reply(exchange, 200, json.writeValueAsString(Map.of("status", 200, "response_body", message)));
        });
        server.createContext("/api/v1/messages/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/ack")) {
                acked.add(messageIdFrom(path));
                reply(exchange, 200, "{\"status\":200,\"response_body\":\"Message acknowledged\"}");
            } else if (path.endsWith("/nack")) {
                nacked.add(messageIdFrom(path));
                reply(exchange, 200, "{\"status\":200,\"response_body\":\"Message reset to Pending\"}");
            } else if (path.endsWith("/heartbeat")) {
                heartbeat(exchange, messageIdFrom(path));
            } else {
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            }
        });
        server.start();
    }

    private void heartbeat(HttpExchange exchange, UUID id) throws IOException {
        heartbeatCalls.incrementAndGet();
        if (failingHeartbeats.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            reply(exchange, 500, "{\"status\":500,\"message\":\"simulated broker failure\"}");
            return;
        }
        int status = heartbeatStatus;
        if (status == 200) {
            heartbeats.add(id);
            reply(exchange, 200, "{\"status\":200,\"response_body\":{\"lease_seconds\":" + leaseSeconds + "}}");
        } else {
            reply(exchange, status, "{\"status\":" + status + ",\"message\":\"The message " + id
                    + " is not in unacked state\"}");
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    void enqueue(String... payloads) {
        pending.addAll(List.of(payloads));
    }

    String payloadOf(UUID id) {
        return delivered.get(id);
    }

    /** "/api/v1/messages/{id}/ack" -> {id} */
    private static UUID messageIdFrom(String path) {
        String[] parts = path.split("/");
        return UUID.fromString(parts[parts.length - 2]);
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
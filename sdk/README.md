# MiniQueue Java SDK

Java client and Spring Boot starter for [MiniQueue](../README.md), a PostgreSQL-backed message broker with at-least-once delivery.

| Module | Use it when |
|---|---|
| `miniqueue-spring-boot-starter` | You have a Spring Boot app. Annotate a method, set two properties, done. |
| `miniqueue-client` | Any other Java 17+ app. Plain Java, one dependency (Jackson). |

## Installation

Releases are built by [JitPack](https://jitpack.io/#srivathsav01/MiniQueue). Add the repository once:

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>
```

Then the module you need:

```xml
<!-- Spring Boot apps -->
<dependency>
    <groupId>com.github.srivathsav01.MiniQueue</groupId>
    <artifactId>miniqueue-spring-boot-starter</artifactId>
    <version>v0.1.0</version>
</dependency>

<!-- Plain Java -->
<dependency>
    <groupId>com.github.srivathsav01.MiniQueue</groupId>
    <artifactId>miniqueue-client</artifactId>
    <version>v0.1.0</version>
</dependency>
```

## Getting an API key

Every call is authenticated. Ask the MiniQueue admin to register your application as a client with the scopes it needs:

```bash
curl -X POST https://<broker>/api/v1/clients \
  -H "Authorization: Bearer <admin key>" \
  -H "Content-Type: application/json" \
  -d '{"name":"email-service","scopes":["consume:email-queue","publish:email.sent"]}'
```

The response contains `api_key`. It is shown only this once, so store it in your secret manager or environment, never in source code.

| Scope | Allows |
|---|---|
| `publish:<topic>` | Publishing to that topic (`publish:*` for any topic) |
| `consume:<queue>` | Consuming, acking, nacking and heartbeating on that queue (`consume:*` for any queue) |
| `admin` | Everything, including managing clients and setting queue leases |

## Spring Boot

```yaml
# application.yaml
miniqueue:
  client:
    base-url: http://localhost:8080
    api-key: ${MINIQUEUE_API_KEY}
```

```java
@Component
class EmailListener {

    @MiniQueueListener(queue = "email-queue")
    public void onOrderPlaced(String payload) {
        // Return normally: the message is acked.
        // Throw: it is nacked and redelivered, then moved to the dead-letter queue after max retries.
    }
}
```

Publish by injecting the auto-configured client anywhere:

```java
@Service
class OrderService {

    private final MiniQueueClient miniQueue;

    OrderService(MiniQueueClient miniQueue) {
        this.miniQueue = miniQueue;
    }

    void placeOrder(Order order) {
        miniQueue.publish("order.placed", toJson(order));
    }
}
```

A listener method must be non-private and take one parameter: `String` for the payload, or `ReceivedMessage` for the payload plus id, queue name and publish time. The queue name supports placeholders: `@MiniQueueListener(queue = "${app.queues.email}")`.

If `miniqueue.client.api-key` is missing, the application fails at startup with a message naming the property, instead of failing later on the first call.

### Configuration

| Property | Default | Meaning |
|---|---|---|
| `miniqueue.client.base-url` | `http://localhost:8080` | Broker URL |
| `miniqueue.client.api-key` | none (required) | API key from `POST /api/v1/clients` |
| `miniqueue.client.instance-id` | random per instance | Tells replicas that share one key apart (see below) |
| `miniqueue.client.connect-timeout` | `5s` | Time to open a connection |
| `miniqueue.client.request-timeout` | `10s` | Time to wait for a response |
| `miniqueue.client.retry.max-attempts` | `3` | Attempts per call (5xx and connection failures only); `1` disables retries |
| `miniqueue.client.retry.initial-backoff` | `200ms` | First retry wait, doubled each time, with random jitter |
| `miniqueue.client.retry.max-backoff` | `5s` | Cap on any single retry wait |
| `miniqueue.client.consumer.concurrency` | `1` | Worker threads per listener (overridable per annotation) |
| `miniqueue.client.consumer.min-poll-interval` | `100ms` | Poll interval while messages are flowing |
| `miniqueue.client.consumer.max-poll-interval` | `5s` | Poll interval ceiling while the queue is empty |
| `miniqueue.client.consumer.shutdown-timeout` | `30s` | How long shutdown waits for in-flight messages |
| `miniqueue.client.consumer.auto-startup` | `true` | Start listeners with the application |
| `miniqueue.client.consumer.heartbeat.enabled` | `true` | Renew each message's lease while its listener runs (see [Leases and heartbeats](#leases-and-heartbeats)) |
| `miniqueue.client.consumer.max-processing-time` | none | Give a message up after its listener has run this long, e.g. `15m` |

## Plain Java

```java
MiniQueueClient client = MiniQueueClient.builder("http://localhost:8080")
        .apiKey(System.getenv("MINIQUEUE_API_KEY"))
        .build();

client.publish("order.placed", "{\"orderId\": 42}");

// One message at a time:
client.consume("email-queue").ifPresent(message -> {
    sendEmail(message.payload());
    client.ack(message.id());
});
// If that can take longer than message.leaseSeconds(), call client.heartbeat(message.id())
// every third of the lease, or use MiniQueueConsumer, which does it for you.

// Or a managed polling loop:
MiniQueueConsumer consumer = MiniQueueConsumer
        .builder(client, "email-queue", message -> sendEmail(message.payload()))
        .concurrency(4)
        .build()
        .start();

// On shutdown:
consumer.close();
```

Create one `MiniQueueClient` per broker and share it: it is thread-safe and holds a pooled HTTP connection.

## Leases and heartbeats

A consumed message is yours for a lease: `message.leaseSeconds()`, set per queue (default 600 seconds). Before the lease runs out you must ack, nack or send a heartbeat, or the broker gives the message to another consumer.

`MiniQueueConsumer` and `@MiniQueueListener` send heartbeats for you while your handler runs, every third of the lease (at least once a second), so a handler can take as long as it needs. If the process dies, the heartbeats stop and the message comes back after one lease. A short lease therefore means fast recovery from crashes, with no limit on how long healthy work may take.

What the consumer does when a heartbeat fails:

| Heartbeat result | What happens |
|---|---|
| `409` or `404`: the message is no longer yours (the lease ran out and it was redelivered) | The handler's thread is **interrupted**, and the message is neither acked nor nacked: another consumer owns it now |
| `5xx`, timeout, connection failure | Logged; tried again on the next tick. Two ticks can fail before the lease runs out |

The interrupt only helps if your handler can be interrupted: blocking calls such as `Thread.sleep`, `BlockingQueue.take` and most I/O stop with an exception, but a CPU-bound loop has to check `Thread.currentThread().isInterrupted()` itself. Either way, its result is not acked.

Heartbeats keep a message alive as long as the process is alive, so a handler stuck forever (a deadlock, a call with no timeout) would hold its message forever. Set `maxProcessingTime(Duration)` (`miniqueue.client.consumer.max-processing-time`) to give such a message up: the heartbeats stop, the handler is interrupted, and the broker redelivers the message after its lease.

Turn heartbeats off (`.heartbeat(false)` or `miniqueue.client.consumer.heartbeat.enabled=false`) only if every handler finishes well within its queue's lease.

An admin sets a queue's lease, from 5 to 43200 seconds, and how many failed attempts its messages get before the dead-letter queue, from 1 to 100. `null` goes back to the broker default:

```java
int lease = adminClient.updateQueueLease("email-queue", 30);
int attempts = adminClient.updateQueueMaxRetries("payments", 1);
```

After a failed attempt (your handler threw, so the message was nacked) the broker waits before offering the message again: about 1s, then 2s, 4s, up to 60s. Messages behind it are not held up meanwhile.

## Identity and instances

The broker takes your identity from the API key: a message you consume is recorded as held by your client's registered name, and only that client can ack or nack it. Requests cannot claim to be someone else.

When several copies of one service run with the same key, give each a distinct instance id. The broker records `email-service@<instance>`, so if copy A stalls and a message is redelivered to copy B, A's late ack is rejected instead of interfering. The starter does this automatically with a random id per instance; with the plain client, set `.instanceId("pod-2")` yourself, for example from the pod or host name. Instance ids follow the broker's name rules: `a-z`, `0-9`, `.`, `_`, `-`.

## Errors

Every failure is an unchecked `MiniQueueException` subclass that mirrors the broker's HTTP contract:

| Exception | HTTP | `isRetryable()` | What to do |
|---|---|---|---|
| `MiniQueueException.BadRequest` | 400 | no | Fix the request (invalid name, missing field) |
| `MiniQueueException.Unauthorized` | 401 | no | The key is missing, wrong or revoked: check configuration, or ask for a new key |
| `MiniQueueException.Forbidden` | 403 | no | The key lacks the scope: ask the admin to grant it |
| `MiniQueueException.NotFound` | 404 | no | The topic, queue or message does not exist |
| `MiniQueueException.Conflict` | 409 | no | The message is no longer held by you (already acked, or its lease ran out and it was redelivered) |
| `MiniQueueException.PayloadTooLarge` | 413 | no | Send a smaller payload (broker default limit: 256 KB) |
| `MiniQueueException.ServerError` | 5xx | yes | Retried automatically with backoff |
| `MiniQueueException.ConnectionFailed` | none | yes | Retried automatically with backoff |

An empty queue is not an error: `consume` returns `Optional.empty()` (HTTP 204).

`MiniQueueConsumer` never stops on these errors. It logs them and keeps polling at the slowest interval, so an admin can fix a missing scope without a restart. Exception messages never contain the API key.

## Delivery semantics

Delivery is **at-least-once**. A message can occasionally be processed twice, for example if an ack is lost, or heartbeats could not reach the broker for a whole lease and the message was redelivered while the first handler was still working. Write handlers to be idempotent: processing the same message twice should have the same effect as processing it once.

## Building from source

```bash
cd sdk
./mvnw test      # client + starter, in dependency order
./mvnw install   # also installs both JARs into ~/.m2 for local use
```

The live checks (`LiveBrokerCheck`, `LiveConsumerCheck`, `LiveLeaseCheck`, `LiveStarterCheck`) run against a real broker and need `MINIQUEUE_ADMIN_KEY` set to its admin key. See the main README.
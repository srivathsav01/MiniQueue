package io.github.srivathsav01.miniqueue.client;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * A message claimed from a queue. Until it is acked or nacked, the broker holds it in
 * the UNACKED state for this consumer, under a lease. If the lease runs out before an
 * ack, nack or heartbeat, the broker redelivers the message to someone else.
 *
 * @param id           use this to ack, nack or heartbeat the message
 * @param queueName    the queue it was consumed from
 * @param payload      the message body exactly as it was published
 * @param publishedAt  when the broker stored it
 * @param leaseSeconds how long this claim lasts without a heartbeat, counted from the
 *                     consume; {@code null} when the broker predates leases
 */
public record ReceivedMessage(UUID id, String queueName, String payload, LocalDateTime publishedAt,
                              Integer leaseSeconds) {

    /** For code written before leases existed, tests in particular. The lease is unknown. */
    public ReceivedMessage(UUID id, String queueName, String payload, LocalDateTime publishedAt) {
        this(id, queueName, payload, publishedAt, null);
    }
}
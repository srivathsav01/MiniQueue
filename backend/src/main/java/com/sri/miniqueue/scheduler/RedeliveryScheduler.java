package com.sri.miniqueue.scheduler;

import com.sri.miniqueue.config.DeliveryPolicy;
import com.sri.miniqueue.dto.ConsumeResponse;
import com.sri.miniqueue.entity.Message;
import com.sri.miniqueue.event.BrokerActivityEvent;
import com.sri.miniqueue.event.BrokerEventType;
import com.sri.miniqueue.event.NewMessageEvent;
import com.sri.miniqueue.metrics.BrokerMetrics;
import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.to.MessageStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@Slf4j
@RequiredArgsConstructor
@Component
public class RedeliveryScheduler {

    private final MessageRepository messageRepository;

    private final ApplicationEventPublisher eventPublisher;

    private final BrokerMetrics brokerMetrics;

    private final DeliveryPolicy deliveryPolicy;

    @Value("${miniqueue.redelivery.batch-size}")
    private int batchSize;

    // Used only for UNACKED rows with no lease, which V9 makes impossible: a safety net
    @Value("${miniqueue.lease.default-seconds:600}")
    private int defaultLeaseSeconds;

    /**
     * Takes back messages whose lease ran out. No backoff here: the message has already
     * waited a whole lease, and the usual cause is a consumer that died, not a bad message.
     */
    @Scheduled(fixedDelayString = "${miniqueue.redelivery.fixed-delay-ms}")
    @Transactional
    public void redeliverExpiredLeases() {
        List<Message> messages = this.messageRepository.claimExpiredLeases(
                MessageStatus.UNACKED.name(), LocalDateTime.now(), batchSize, defaultLeaseSeconds);
        if (messages.isEmpty()) {
            log.debug("No expired leases");
            return;
        }
        AtomicInteger deadCount = new AtomicInteger(0);
        messages.forEach(msg -> {
            int retries = (msg.getRetryCount() != null ? msg.getRetryCount() : 0) + 1;
            String queueName = msg.getQueue().getName();
            // Either way the message leaves UNACKED, so nobody holds a lease on it any more
            msg.setLeaseExpiresAt(null);
            msg.setAvailableAt(null);
            if (retries >= deliveryPolicy.maxRetriesFor(msg.getQueue())) {
                // consumer_id and unacked_at stay: the DLQ page shows who held it last
                msg.setStatus(MessageStatus.DEAD);
                msg.setSettledAt(LocalDateTime.now());
                deadCount.incrementAndGet();
                brokerMetrics.incrementDead();
                eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.DEAD, queueName,
                        "Message " + msg.getId() + " dead. Max retries exceeded", LocalDateTime.now()));
            } else {
                msg.setStatus(MessageStatus.PENDING);
                msg.setUnackedAt(null);
                msg.setConsumerId(null);
                brokerMetrics.incrementRedelivered();
                eventPublisher.publishEvent(new BrokerActivityEvent(BrokerEventType.REDELIVERED, queueName,
                        "Message " + msg.getId() + " redelivered - retry " + retries, LocalDateTime.now()));
                notifyAvailable(msg);
            }
            msg.setRetryCount(retries);
        });
        log.info("Redelivering {} messages with expired leases", messages.size() - deadCount.get());
        if (deadCount.get() > 0) {
            log.warn("Messages moved to dead-letter queue: {}", deadCount.get());
        }
        this.messageRepository.saveAll(messages);
    }

    /**
     * Ends the backoff of nacked messages whose wait is over: clears available_at and wakes a
     * consumer. Polling consumers don't need this (consume already skips only messages that
     * are still waiting), but WebSocket consumers only hear about a message through a wake-up.
     */
    @Scheduled(fixedDelayString = "${miniqueue.redelivery.fixed-delay-ms}")
    @Transactional
    public void releaseDelayedMessages() {
        List<Message> due = this.messageRepository.claimDueDelayedMessages(LocalDateTime.now(), batchSize);
        if (due.isEmpty()) {
            return;
        }
        due.forEach(msg -> {
            msg.setAvailableAt(null);
            notifyAvailable(msg);
        });
        this.messageRepository.saveAll(due);
        log.debug("Released {} messages after their retry backoff", due.size());
    }

    /** Wakes one connected consumer. Sent after commit, so it sees the message as available. */
    private void notifyAvailable(Message msg) {
        String queueName = msg.getQueue().getName();
        eventPublisher.publishEvent(new NewMessageEvent(
                ConsumeResponse.builder().messageId(msg.getId()).queueName(queueName).build(), queueName));
    }
}
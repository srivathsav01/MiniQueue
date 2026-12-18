package com.sri.miniqueue.scheduler;

import com.sri.miniqueue.repository.MessageRepository;
import com.sri.miniqueue.to.MessageStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * Deletes messages some time after they were acked or dead-lettered, so the message table
 * holds recent history instead of growing forever. ACKED and DEAD have separate retentions:
 * dead messages usually need a person to look at them, so they are kept longer by default.
 * PENDING and UNACKED messages are never touched.
 */
@Slf4j
@Component
public class MessageRetention {

    /** At most this many batches per run, so one run can't hog a connection for long. */
    static final int MAX_BATCHES_PER_RUN = 100;

    private final MessageRepository messageRepository;
    private final Duration ackedRetention;
    private final Duration deadRetention;
    private final int batchSize;

    public MessageRetention(MessageRepository messageRepository,
                            @Value("${miniqueue.retention.acked:7d}") Duration ackedRetention,
                            @Value("${miniqueue.retention.dead:30d}") Duration deadRetention,
                            @Value("${miniqueue.retention.batch-size:1000}") int batchSize) {
        if (ackedRetention.isNegative() || deadRetention.isNegative()) {
            throw new IllegalStateException("miniqueue.retention.acked and .dead must not be negative (0s keeps forever)");
        }
        if (batchSize < 1) {
            throw new IllegalStateException("miniqueue.retention.batch-size must be at least 1");
        }
        this.messageRepository = messageRepository;
        this.ackedRetention = ackedRetention;
        this.deadRetention = deadRetention;
        this.batchSize = batchSize;
    }

    /** How many messages one run deleted. */
    public record Result(int acked, int dead) { }

    // Not at startup: the first run waits a minute, so a deploy doesn't start with a big delete.
    @Scheduled(fixedDelayString = "${miniqueue.retention.fixed-delay-ms:3600000}",
            initialDelayString = "${miniqueue.retention.initial-delay-ms:60000}")
    public Result purge() {
        LocalDateTime now = LocalDateTime.now();
        int stamped = messageRepository.stampMissingSettledAt(now);
        if (stamped > 0) {
            log.info("Gave {} settled messages without a settled time one, counting from now", stamped);
        }
        Result result = new Result(
                purge(MessageStatus.ACKED, ackedRetention, now),
                purge(MessageStatus.DEAD, deadRetention, now));
        if (result.acked() > 0 || result.dead() > 0) {
            log.info("Retention deleted {} acked messages older than {} and {} dead messages older than {}",
                    result.acked(), ackedRetention, result.dead(), deadRetention);
        }
        return result;
    }

    private int purge(MessageStatus status, Duration retention, LocalDateTime now) {
        if (retention.isZero()) {
            return 0; // 0s: keep forever
        }
        LocalDateTime cutoff = now.minus(retention);
        int total = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            int deleted = messageRepository.deleteSettledBefore(status.name(), cutoff, batchSize);
            total += deleted;
            if (deleted < batchSize) {
                return total; // nothing left past the cutoff
            }
        }
        log.warn("Retention stopped after {} {} messages; the rest are deleted on the next run", total, status);
        return total;
    }
}
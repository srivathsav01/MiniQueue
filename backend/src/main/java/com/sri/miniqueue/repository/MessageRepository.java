package com.sri.miniqueue.repository;

import com.sri.miniqueue.dto.MessageStatusCount;
import com.sri.miniqueue.entity.Message;
import com.sri.miniqueue.entity.Queue;
import com.sri.miniqueue.to.MessageStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface MessageRepository extends JpaRepository<Message, UUID> {

    // Skips messages still waiting out their retry backoff. A delayed message keeps its place:
    // once its time comes it is the oldest again, so a retry is not sent to the back of the queue.
    @Query(value = "SELECT m.* FROM message m WHERE m.queue_id = :queue_id AND m.status = :status " +
            "AND (m.available_at IS NULL OR m.available_at <= :now) " +
            "ORDER BY m.published_at ASC LIMIT 1 FOR UPDATE SKIP LOCKED", nativeQuery = true)
    Optional<Message> claimNextPending(@Param("queue_id") UUID queue_id, @Param("status") String status,
                                       @Param("now") LocalDateTime now);

    // PENDING messages whose backoff is over, for the release job to clear and announce.
    @Query(value = "SELECT m.* FROM message m WHERE m.status = 'PENDING' AND m.available_at <= :now " +
            "ORDER BY m.available_at ASC LIMIT :limit FOR UPDATE SKIP LOCKED", nativeQuery = true)
    List<Message> claimDueDelayedMessages(@Param("now") LocalDateTime now, @Param("limit") int limit);

    @Query("SELECT m.queue.id as queueId, m.status as status, COUNT(m) as count " +
            "FROM Message m GROUP BY m.queue.id, m.status")
    List<MessageStatusCount> countByQueueAndStatus();

    // Keyset pagination, newest first: the messages strictly older than the cursor's
    // (published_at, id). Callers ask for one row more than the page size, to learn whether
    // another page exists. Served by idx_message_dead_published_id (V11).
    @Query(value = "SELECT m.* FROM message m WHERE m.status = 'DEAD' " +
            "AND (m.published_at, m.id) < (:beforePublishedAt, :beforeId) " +
            "ORDER BY m.published_at DESC, m.id DESC LIMIT :limit", nativeQuery = true)
    List<Message> findDeadPage(@Param("beforePublishedAt") LocalDateTime beforePublishedAt,
                               @Param("beforeId") UUID beforeId, @Param("limit") int limit);

    @Query("SELECT COUNT(m) FROM Message m WHERE m.queue.name = :queueName AND m.status = :status")
    Long countByQueueNameAndStatus(@Param("queueName") String queueName, @Param("status") MessageStatus status);

    // Retention: deletes up to :limit messages of one status settled before :cutoff, and returns
    // how many. One small batch per call (and per transaction), so no single statement runs long
    // or holds many locks. SKIP LOCKED: a message being replayed right now is left alone.
    @Modifying
    @Transactional
    @Query(value = "DELETE FROM message WHERE id IN (SELECT m.id FROM message m WHERE m.status = :status " +
            "AND m.settled_at < :cutoff LIMIT :limit FOR UPDATE SKIP LOCKED)", nativeQuery = true)
    int deleteSettledBefore(@Param("status") String status, @Param("cutoff") LocalDateTime cutoff,
                            @Param("limit") int limit);

    // Retention: gives a settled_at to messages settled by an instance that predates the column.
    // Counting from now keeps them for one more full retention period, never less.
    @Modifying
    @Transactional
    @Query(value = "UPDATE message SET settled_at = :now WHERE settled_at IS NULL " +
            "AND status IN ('ACKED', 'DEAD')", nativeQuery = true)
    int stampMissingSettledAt(@Param("now") LocalDateTime now);

    // Same keyset pagination for one queue's messages, any status. Served by idx_message_queue_published_id (V11).
    @Query(value = "SELECT m.* FROM message m WHERE m.queue_id = :queueId " +
            "AND (m.published_at, m.id) < (:beforePublishedAt, :beforeId) " +
            "ORDER BY m.published_at DESC, m.id DESC LIMIT :limit", nativeQuery = true)
    List<Message> findQueuePage(@Param("queueId") UUID queueId,
                                @Param("beforePublishedAt") LocalDateTime beforePublishedAt,
                                @Param("beforeId") UUID beforeId, @Param("limit") int limit);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM Message m WHERE m.id = :id")
    Optional<Message> findByIdForUpdate(@Param("id") UUID id);

    // V9 makes a NULL lease on an UNACKED row impossible. The COALESCE stays as a cheap safety
    // net, so a row like that, if one ever appeared, would still be redelivered instead of stuck.
    @Query(value = "SELECT m.* FROM message m WHERE m.status = :status " +
            "AND COALESCE(m.lease_expires_at, m.unacked_at + make_interval(secs => :defaultLeaseSeconds)) < :now " +
            "ORDER BY COALESCE(m.lease_expires_at, m.unacked_at) ASC LIMIT :limit FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<Message> claimExpiredLeases(@Param("status") String status,
                                     @Param("now") LocalDateTime now,
                                     @Param("limit") int limit,
                                     @Param("defaultLeaseSeconds") int defaultLeaseSeconds);
}

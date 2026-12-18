package com.sri.miniqueue.entity;

import com.sri.miniqueue.to.MessageStatus;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;
import java.util.UUID;

@Getter
@Setter
@Entity
public class Message {

    @Id
    @Column(nullable = false,updatable = false)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false, columnDefinition = "text")
    private String payload;

    @Column(nullable = false)
    @Enumerated(EnumType.STRING)
    private MessageStatus status;

    @Column
    private Integer retryCount;

    @Column
    private String consumerId;

    @Column(insertable = false, updatable = false)
    private LocalDateTime publishedAt;

    @Column
    private LocalDateTime unackedAt;

    @Column
    private LocalDateTime leaseExpiresAt;

    /** A nacked message can't be consumed before this time (retry backoff). Null: right away. */
    @Column
    private LocalDateTime availableAt;

    /** When the message was acked or dead-lettered; null while it is still in play. Retention deletes by this. */
    @Column
    private LocalDateTime settledAt;

    @ManyToOne()
    @JoinColumn(name="queue_id", referencedColumnName ="id", nullable = false)
    private Queue queue;
}

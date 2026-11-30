package com.sri.miniqueue.entity;

import jakarta.persistence.*;
import lombok.*;

import java.util.UUID;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
public class Queue {

    @Id
    @Column(nullable = false,updatable = false)
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(nullable = false,unique = true)
    private String name;

    /** Lease length for messages in this queue. Null means miniqueue.lease.default-seconds. */
    @Column
    private Integer leaseSeconds;

    /** Failed attempts before a message goes to the DLQ. Null means miniqueue.redelivery.max-retries. */
    @Column
    private Integer maxRetries;

    @ManyToOne()
    @JoinColumn(name="topic_id", referencedColumnName ="id")
    private Topic topic;
}

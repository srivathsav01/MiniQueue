package com.sri.miniqueue.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.util.UUID;

@Getter
@Setter
@ToString
public class QueueResponse {

    @JsonProperty("id")
    private UUID id;

    private String name;

    private String topicName;

    @JsonProperty("lease_seconds")
    private Integer leaseSeconds;

    /** The lease consumers actually get: lease_seconds, or the broker default when that is null. */
    @JsonProperty("effective_lease_seconds")
    private int effectiveLeaseSeconds;

    /** Failed attempts before the DLQ. Null: this queue uses the broker default. */
    @JsonProperty("max_retries")
    private Integer maxRetries;

    @JsonProperty("effective_max_retries")
    private int effectiveMaxRetries;
}

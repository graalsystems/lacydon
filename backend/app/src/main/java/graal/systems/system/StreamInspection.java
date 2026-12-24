package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * What the inspection of a stream (Kafka or Pulsar) returns, read-only. Values are TEXT (never interpreted
 * server side) truncated at {@link #MAX_VALUE_BYTES}; the total of a response does not exceed {@link
 * #MAX_TOTAL_BYTES}.
 */
@Data
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StreamInspection implements Serializable {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;
    public static final int MAX_VALUE_BYTES = 4 * 1024;
    public static final int MAX_TOTAL_BYTES = 1024 * 1024;
    public static final int MAX_TOPICS = 1000;

    /** {@code kafka} ou {@code pulsar}. */
    private String engine;
    private String topic;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<Topic> topics = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<PartitionInfo> partitions = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<Message> messages = new ArrayList<>();
    /** Topics, partitions or messages were left out (caps above). */
    private boolean truncated;
    @JsonProperty("elapsed_ms")
    private long elapsedMs;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Topic implements Serializable {
        private String name;
        private Integer partitions;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class PartitionInfo implements Serializable {
        private int partition;
        @JsonProperty("begin_offset")
        private Long beginOffset;
        @JsonProperty("end_offset")
        private Long endOffset;
        /** Messages retained in the partition (Kafka: end - start; Pulsar: ledger entries). */
        private Long messages;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Message implements Serializable {
        /** Kafka : {@code partition:offset} ; Pulsar : {@code ledger:entry}. */
        private String id;
        private int partition;
        private Long offset;
        private Instant timestamp;
        private String key;
        /** The text of the message (UTF-8, invalid characters replaced), truncated at 4 KiB. */
        private String value;
        @JsonProperty("value_truncated")
        private boolean valueTruncated;
        /** Size of the message in bytes, before truncation. */
        @JsonProperty("value_size")
        private Long valueSize;
    }
}

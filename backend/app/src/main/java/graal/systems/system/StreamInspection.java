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
 * Ce que l'inspection d'un flux rend (Kafka ou Pulsar), en lecture seule. Les valeurs sont du TEXTE (jamais interprété
 * côté serveur) tronqué à {@link #MAX_VALUE_BYTES} ; le total d'une réponse ne dépasse pas {@link #MAX_TOTAL_BYTES}.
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
    /** Des sujets, des partitions ou des messages ont été écartés (plafonds ci-dessus). */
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
        /** Messages retenus dans la partition (Kafka : fin - début ; Pulsar : entrées du ledger). */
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
        /** Le texte du message (UTF-8, caractères invalides remplacés), tronqué à 4 Kio. */
        private String value;
        @JsonProperty("value_truncated")
        private boolean valueTruncated;
        /** Taille du message en octets, avant troncature. */
        @JsonProperty("value_size")
        private Long valueSize;
    }
}

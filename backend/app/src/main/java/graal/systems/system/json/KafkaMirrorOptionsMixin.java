package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;

import java.util.List;

/** Le type {@code kafka-mirror} (ADR 0105, lot H10). */
@JsonTypeName("kafka-mirror")
public abstract class KafkaMirrorOptionsMixin {

    @JsonProperty("source_stream_id")
    private String sourceStreamId;

    @JsonProperty("target_stream_id")
    private String targetStreamId;

    @JsonProperty("topics")
    private List<String> topics;

    @JsonProperty("source_password_env")
    private String sourcePasswordEnv;

    @JsonProperty("target_password_env")
    private String targetPasswordEnv;

    @JsonProperty("duration_seconds")
    private Integer durationSeconds;
}

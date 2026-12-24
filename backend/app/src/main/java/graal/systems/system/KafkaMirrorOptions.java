package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

import java.util.List;

/**
 * The {@code kafka-mirror} type (ADR 0105, lot H10): MirrorMaker 2 in dedicated mode in the {@code kafka}
 * image, from
 * one Kafka stream (external or managed) to another, for {@code duration_seconds}. SASL passwords are secrets
 * OF THE JOB
 * ({@code secrets}), named here and read from the run environment — like Sqoop's {@code password_env}.
 */
@Data
public class KafkaMirrorOptions extends Options {
    private String sourceStreamId;
    private String targetStreamId;
    /** The replicated topics: regular expressions of topic names (MirrorMaker 2 allow list). */
    private List<String> topics;
    private String sourcePasswordEnv;
    private String targetPasswordEnv;
    /** The replication window (default 3600 s, 7 days at most): at its end, the run ends successfully. */
    private Integer durationSeconds;
}

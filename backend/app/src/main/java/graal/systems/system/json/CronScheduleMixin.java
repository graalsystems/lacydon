package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeName;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.ext.javatime.ser.ZoneIdSerializer;
import graal.systems.system.Cron;
import graal.systems.core.json.ZoneIdDeserializer;

import java.time.ZoneId;

@JsonTypeName("cron")
public abstract class CronScheduleMixin {

    @JsonProperty("cron_expression")
    @JsonDeserialize(using = CronDeserializer.class)
    @JsonSerialize(using = CronSerializer.class)
    private Cron cron;

    @JsonProperty("timezone")
    @JsonDeserialize(using = ZoneIdDeserializer.class)
    @JsonSerialize(using = ZoneIdSerializer.class)
    private ZoneId timezone;

    @JsonProperty("infrastructure_id")
    private String infrastructureId;

    @JsonProperty("device_id")
    private String deviceId;

    // Addition of 2026-10-06: NON_EMPTY, absent from the JSON as long as it is not set (ADR 0014).
    @JsonProperty("catch_up")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private String catchUp;

}

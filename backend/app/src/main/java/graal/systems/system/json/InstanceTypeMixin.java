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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import graal.systems.core.json.DataSizeDeserializer;
import graal.systems.core.json.DataSizeSerializer;
import org.springframework.util.unit.DataSize;

import java.math.BigDecimal;

public abstract class InstanceTypeMixin {

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    private DataSize memory;

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    private DataSize storage;

    @JsonDeserialize(using = DataSizeDeserializer.class)
    @JsonSerialize(using = DataSizeSerializer.class)
    @JsonProperty("gpu_memory")
    private DataSize gpuMemory;

    // Issue tranibor-agents#104: read by the agent to bound its spend BEFORE launching. Read-only (a POST that
    // carries them does not write them); NON_EMPTY (ADR 0014): absent when the price grid has no price for this
    // type.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "price_per_minute", access = JsonProperty.Access.READ_ONLY)
    private BigDecimal pricePerMinute;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "price_currency", access = JsonProperty.Access.READ_ONLY)
    private String priceCurrency;
}

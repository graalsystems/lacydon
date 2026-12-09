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

    // Issue tranibor-agents#104 : lus par l'agent pour borner sa dépense AVANT de lancer. Lecture seule (un POST qui
    // les porte ne les écrit pas) ; NON_EMPTY (ADR 0014) : absents quand la grille n'a pas de prix pour ce type.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "price_per_minute", access = JsonProperty.Access.READ_ONLY)
    private BigDecimal pricePerMinute;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "price_currency", access = JsonProperty.Access.READ_ONLY)
    private String priceCurrency;
}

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

@JsonTypeName("kafka")
public abstract class KafkaOptionsMixin {
    @JsonProperty("number_brokers")
    private String numberBrokers;
    @JsonProperty("broker_instance_type")
    private String brokerInstanceType;
}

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

/**
 * The MANAGED Pulsar stream (debt 53): without this type name, `{"type":"pulsar"}` did not deserialize
 * into {@link graal.systems.system.PulsarOptions} — the managed Pulsar stream was unreachable through the API
 * (2026-10-19). Distinct from the `pulsar` JOB type ({@link PulsarJobOptionsMixin}): another polymorphic base.
 */
@JsonTypeName("pulsar")
public abstract class PulsarOptionsMixin {
    @JsonProperty("number_brokers")
    private String numberBrokers;
    @JsonProperty("broker_instance_type")
    private String brokerInstanceType;
}

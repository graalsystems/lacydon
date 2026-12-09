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
 * Le flux Pulsar GÉRÉ (dette 53) : sans ce nom de type, `{"type":"pulsar"}` ne se désérialisait pas
 * en {@link graal.systems.system.PulsarOptions} — le flux Pulsar géré était inatteignable par l'API
 * (2026-10-19). Distinct du type de JOB `pulsar` ({@link PulsarJobOptionsMixin}) : autre base polymorphe.
 */
@JsonTypeName("pulsar")
public abstract class PulsarOptionsMixin {
    @JsonProperty("number_brokers")
    private String numberBrokers;
    @JsonProperty("broker_instance_type")
    private String brokerInstanceType;
}

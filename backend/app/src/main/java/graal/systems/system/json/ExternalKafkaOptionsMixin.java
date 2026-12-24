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

/** A connected external Kafka (ADR 0105, lot H10). */
@JsonTypeName("external-kafka")
public abstract class ExternalKafkaOptionsMixin {

    @JsonProperty("bootstrap_servers")
    private List<String> bootstrapServers;

    @JsonProperty("security_protocol")
    private String securityProtocol;

    @JsonProperty("sasl_mechanism")
    private String saslMechanism;

    @JsonProperty("sasl_username")
    private String saslUsername;
}

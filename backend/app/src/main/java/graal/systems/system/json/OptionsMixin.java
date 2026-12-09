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
import com.fasterxml.jackson.annotation.JsonTypeInfo;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
public abstract class OptionsMixin {
    @JsonProperty("docker_image")
    private String dockerImage;
    @JsonProperty("instance_type")
    private String instanceType;
    /** Lot L1 (ADR 0083 §2) : ids des connexions de données du projet ouvertes à l'egress du run. */
    @JsonProperty("connections")
    private java.util.List<String> connections;
    /** ADR 0109 : les connexions du projet liées au job (rôle, préfixe des variables du run). Absent : omis. */
    @JsonProperty("connection_bindings")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    private java.util.List<graal.systems.system.ConnectionBinding> connectionBindings;
}

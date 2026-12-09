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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import tools.jackson.databind.annotation.JsonSerialize;
import graal.systems.core.Target;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class DeviceMixin {
    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private String type;
    @JsonView(Views.Public.class)
    private String location;
    @JsonView(Views.Public.class)
    private String country;
    @JsonView(Views.Public.class)
    private String name;
    @JsonView(Views.Public.class)
    private String description;
    @JsonView(Views.Public.class)
    private Map<String, String> labels = new HashMap<>();
    @JsonView(Views.Public.class)
    private Map<String, String> properties = new HashMap<>();
    @JsonView(Views.Internal.class)
    private Target target;
    @JsonView(Views.Public.class)
    @JsonProperty("allowed_instance_types")
    private List<String> allowedInstanceTypes;

    @JsonView(Views.Public.class)
    private boolean trusted;

    @JsonIgnore
    private PublicKey publicKey;

    @JsonProperty(value = "private_key", access = JsonProperty.Access.READ_ONLY)
    @JsonSerialize(using = PrivateKeySerializer.class)
    private PrivateKey privateKey;

    // ADR 0085 : écrits par la plateforme seule ; NON_EMPTY, absents d'un device kubeconfig (ADR 0014).
    @JsonView(Views.Public.class)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "online", access = JsonProperty.Access.READ_ONLY)
    private Boolean online;
    @JsonView(Views.Public.class)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "last_seen", access = JsonProperty.Access.READ_ONLY)
    private Instant lastSeen;
    @JsonView(Views.Public.class)
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(value = "agent_version", access = JsonProperty.Access.READ_ONLY)
    private String agentVersion;

    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Internal.class)
    private Metadata metadata;

    // ADR 0085 (lot E4) : agent | kubeconfig, calculé depuis target.mode (qui reste interne), en lecture seule.
    @JsonView(Views.Public.class)
    @JsonProperty(value = "mode", access = JsonProperty.Access.READ_ONLY)
    public abstract String getMode();
}

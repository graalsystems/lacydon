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
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Target;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class InfrastructureMixin {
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
    @JsonView(Views.Internal.class)
    private Target target;
    @JsonView(Views.Public.class)
    @JsonProperty("allowed_instance_types")
    private List<String> allowedInstanceTypes;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Internal.class)
    private Metadata metadata;
    /** Lu seulement (2026-10-24) : un corps de requête ne le pose jamais, InfrastructureManager le calcule. */
    @JsonView(Views.Public.class)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private boolean trusted;
}

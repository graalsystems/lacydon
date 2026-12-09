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
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.system.Library;
import graal.systems.system.Notifications;
import graal.systems.system.Options;
import graal.systems.system.Schedule;
import graal.systems.system.Sla;
import graal.systems.core.Metadata;
import graal.systems.core.Views;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class JobMixin {
    @JsonView(Views.Public.class)
    private String id;
    @JsonView(Views.Public.class)
    private String name;
    @JsonView(Views.Public.class)
    private String description;
    @JsonView(Views.Public.class)
    private List<Library> libraries;
    @JsonView(Views.Public.class)
    private List<String> secrets;
    @JsonView(Views.Public.class)
    private List<String> parameters;
    @JsonView(Views.Public.class)
    private Map<String, String> labels = new HashMap<>();
    @JsonView(Views.Public.class)
    private Notifications notifications;
    @JsonView(Views.Public.class)
    private Sla sla;
    @JsonView(Views.Public.class)
    private Options options;
    @JsonView(Views.Public.class)
    @JsonProperty("timeout_seconds")
    private Long timeoutSeconds = 600L;
    @JsonView(Views.Public.class)
    @JsonProperty("max_retries")
    private Long maxRetries = 4L;
    @JsonView(Views.Public.class)
    @JsonProperty("project_id")
    private String projectId;
    @JsonView(Views.Public.class)
    @JsonProperty("identity_id")
    private String identityId;
    @JsonView(Views.Public.class)
    private Instant created;
    @JsonView(Views.Public.class)
    private Instant updated;
    @JsonView(Views.Public.class)
    private Schedule schedule;
    @JsonView(Views.Internal.class)
    private Metadata metadata;

    @JsonIgnore
    abstract boolean isNew();

}

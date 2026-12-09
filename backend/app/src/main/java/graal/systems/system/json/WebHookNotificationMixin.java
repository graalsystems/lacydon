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
import com.fasterxml.jackson.annotation.JsonTypeName;

/**
 * Les trois champs du 2026-10-19 sont {@code NON_EMPTY} / {@code NON_NULL} : une notification qui ne
 * les a pas s'écrit octet pour octet comme avant (ADR 0014).
 */
@JsonTypeName("webhook")
public abstract class WebHookNotificationMixin {
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String id;
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String secret;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonProperty("include_log_tail")
    private Boolean includeLogTail;
}

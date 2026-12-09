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
import com.fasterxml.jackson.annotation.JsonTypeName;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;

@JsonView({Views.Internal.class})
@JsonTypeName("kubernetes")
public abstract class KubernetesTargetMixin {

    private String context;
    private String type;
    private String subtype;
    private String mode;
    @JsonProperty("auth_mode")
    private String authMode;
    private String kubeconfig;
    /** Addition du 2026-10-23 : absente du JSON tant qu'elle est vide (contrat octet pour octet, ADR 0014). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String namespace;
    /** Jamais sérialisé ni lu (2026-10-24) : déduit de Infrastructure.trusted, voir KubernetesTarget#untrusted. */
    @JsonIgnore
    private boolean untrusted;

}

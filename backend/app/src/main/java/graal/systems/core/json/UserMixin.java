package graal.systems.core.json;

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

public abstract class UserMixin {

    // Dette 15 (2026-10-03) : sérialisé `remoteUserId` (camelCase), hors contrat. Déclaré au contrat
    // sous `remote_user_id`, omis quand il est inconnu (NON_EMPTY, ADR 0014). Un PATCH ne le change
    // pas (JsonUtils.DESIGNATION).
    @JsonProperty("remote_user_id")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private String remoteUserId;
    // Accepté en ENTRÉE (création d'un utilisateur, transmis à Keycloak), jamais sérialisé.
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String password;

    @JsonIgnore
    abstract boolean isNew();

}

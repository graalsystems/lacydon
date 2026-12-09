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

import com.fasterxml.jackson.annotation.JsonProperty;

public abstract class ContactMixin {
    @JsonProperty("first_name")
    private String firstName;
    @JsonProperty("last_name")
    private String lastName;
    /** Caché des patchs (audit du 2026-10-25) : la réponse le retire par copie (forApi), pas par une vue. */
    @com.fasterxml.jackson.annotation.JsonView(graal.systems.core.Views.Internal.class)
    private String password;
}

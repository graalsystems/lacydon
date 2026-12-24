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
    /** Hidden from patches (audit of 2026-10-25): the response removes it by copy (forApi), not through a view. */
    @com.fasterxml.jackson.annotation.JsonView(graal.systems.core.Views.Internal.class)
    private String password;
}

package graal.systems.core;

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

import lombok.Data;

@Data
public class Contact {
    private String firstName;
    private String lastName;
    private String email;
    /** Jamais dans un journal (2026-10-19) : clair jusqu'au scellement, scellé ensuite. */
    @lombok.ToString.Exclude
    private String password;
    private String phone;
}

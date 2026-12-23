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
    /** Never in a log (2026-10-19): in clear text until sealing, sealed afterwards. */
    @lombok.ToString.Exclude
    private String password;
    private String phone;
}

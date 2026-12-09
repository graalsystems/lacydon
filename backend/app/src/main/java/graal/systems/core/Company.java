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
public class Company {
    private String name;
    private String website;
    private String address;
    private String city;
    private String country;
    private String countryCode;
    private String postalCode;
    private String vatId;
}

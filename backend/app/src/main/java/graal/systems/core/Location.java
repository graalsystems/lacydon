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

import java.io.Serializable;

@Data
public class Location implements Serializable {
    private String city;
    private String state;
    private String country;
    private String altitude;
    private String latitude;
    private String longitude;
}

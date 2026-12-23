package graal.systems.system;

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

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public abstract class ExternalStreamOptions extends StreamOptions {
    private String host;
    private Integer port;
    // No `type` field (2026-10-03): it is the polymorphic discriminator of StreamOptions
    // (@JsonTypeInfo property = "type"). The field of the same name, never read (the driver is chosen by
    // instanceof, ExternalJdbc), was written AFTER the discriminator, as null: a JSON round trip
    // lost the type, and every PATCH of an external warehouse came out as 500 (InvalidTypeIdException).
}

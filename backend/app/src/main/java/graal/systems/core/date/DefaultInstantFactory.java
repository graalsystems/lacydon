package graal.systems.core.date;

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

import java.time.Instant;

public class DefaultInstantFactory implements InstantFactory {

    @Override
    public Instant now() {
        return Instant.now();
    }
}

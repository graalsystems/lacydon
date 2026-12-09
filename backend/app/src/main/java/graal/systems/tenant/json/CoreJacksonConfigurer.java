package graal.systems.tenant.json;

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

import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.MapperBuilder;
import graal.systems.core.Tenant;
import graal.systems.core.json.SharedJacksonConfigurer;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {
        SharedJacksonConfigurer.configure(builder);
    }
}

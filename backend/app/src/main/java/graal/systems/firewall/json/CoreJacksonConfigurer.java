package graal.systems.firewall.json;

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

import tools.jackson.databind.cfg.MapperBuilder;
import graal.systems.core.FirewallRule;
import graal.systems.core.json.FirewallRuleMixin;
import graal.systems.core.json.SharedJacksonConfigurer;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {


        SharedJacksonConfigurer.configure(builder);

        builder.addMixIn(FirewallRule.class, FirewallRuleMixin.class);

    }
}

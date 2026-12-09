package graal.systems.support.json;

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
import graal.systems.core.json.SharedJacksonConfigurer;
import graal.systems.support.*;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {
        SharedJacksonConfigurer.configure(builder);

        builder.addMixIn(Ticket.class, TicketMixin.class);
        builder.addMixIn(Details.class, DetailsMixin.class);
        builder.addMixIn(SubscriptionDetails.class, SubscriptionDetailsMixin.class);
        builder.addMixIn(QuotaDetails.class, QuotaDetailsMixin.class);
        builder.addMixIn(IssueDetails.class, IssueDetailsMixin.class);
        builder.registerSubtypes(
                SubscriptionDetails.class,
                QuotaDetails.class,
                IssueDetails.class
        );
    }
}

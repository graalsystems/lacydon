package graal.systems.billing.json;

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
import graal.systems.billing.*;
import graal.systems.core.json.SharedJacksonConfigurer;
import tools.jackson.datatype.javax.money.JavaxMoneyModule;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {
        SharedJacksonConfigurer.configure(builder);

        // org.zalando:jackson-datatype-money (MoneyModule) is replaced by the official
        // Jackson 3 module tools.jackson.datatype:jackson-datatype-javax-money (JavaxMoneyModule).
        // SharedJacksonConfigurer.configure(...) already registers it; registration is idempotent
        // (same module identity) and it is kept here so that this configurer stays readable on its own.
        builder.addModule(new JavaxMoneyModule());

        builder.addMixIn(Invoice.class, InvoiceMixin.class);
        builder.addMixIn(InvoiceItem.class, InvoiceItemMixin.class);
        builder.addMixIn(Transaction.class, TransactionMixin.class);
        builder.addMixIn(Price.class, PriceMixin.class);
        builder.addMixIn(Request.class, RequestMixin.class);
    }
}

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

        // org.zalando:jackson-datatype-money (MoneyModule) est remplacé par le module officiel
        // Jackson 3 tools.jackson.datatype:jackson-datatype-javax-money (JavaxMoneyModule).
        // SharedJacksonConfigurer.configure(...) l'enregistre déjà ; l'enregistrement est idempotent
        // (même identité de module) et on le garde ici pour que ce configurer reste lisible seul.
        builder.addModule(new JavaxMoneyModule());

        builder.addMixIn(Invoice.class, InvoiceMixin.class);
        builder.addMixIn(InvoiceItem.class, InvoiceItemMixin.class);
        builder.addMixIn(Transaction.class, TransactionMixin.class);
        builder.addMixIn(Price.class, PriceMixin.class);
        builder.addMixIn(Request.class, RequestMixin.class);
    }
}

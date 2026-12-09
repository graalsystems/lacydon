package graal.systems.meta.json;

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
import graal.systems.core.Database;
import graal.systems.core.Field;
import graal.systems.core.Layer;
import graal.systems.core.Table;

public class CoreJacksonConfigurer {

    public static void configure(MapperBuilder<?, ?> builder) {
        SharedJacksonConfigurer.configure(builder);

        builder.addMixIn(Table.class, TableMixin.class);
        builder.addMixIn(Database.class, DatabaseMixin.class);
        builder.addMixIn(Layer.class, LayerMixin.class);
        builder.addMixIn(graal.systems.meta.TableSearchResult.class, TableSearchResultMixin.class);
        builder.addMixIn(Field.class, FieldMixin.class);
    }
}

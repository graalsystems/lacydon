package graal.systems.core.json;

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

import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;

import java.io.IOException;
import java.time.ZoneId;

public class ZoneIdDeserializer extends StdDeserializer<ZoneId> {

    public ZoneIdDeserializer() {
        super(ZoneId.class);
    }

    @Override
    public ZoneId deserialize(JsonParser jsonParser, DeserializationContext deserializationContext) {
        return ZoneId.of(jsonParser.getValueAsString());
    }
}

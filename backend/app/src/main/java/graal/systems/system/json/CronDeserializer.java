package graal.systems.system.json;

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
import graal.systems.system.Cron;
import graal.systems.system.Crons;

import java.io.IOException;

public class CronDeserializer extends StdDeserializer<Cron> {

    public CronDeserializer() {
        super(Cron.class);
    }

    @Override
    public Cron deserialize(JsonParser jsonParser, DeserializationContext deserializationContext) {
        return Crons.parse(jsonParser.getValueAsString());
    }
}

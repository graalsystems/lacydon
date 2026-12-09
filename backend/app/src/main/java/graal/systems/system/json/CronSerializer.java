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

import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ser.std.StdSerializer;
import graal.systems.system.Cron;

import java.io.IOException;

public class CronSerializer extends StdSerializer<Cron> {

    public CronSerializer() {
        super(Cron.class);
    }

    @Override
    public void serialize(Cron cron, JsonGenerator jsonGenerator, SerializationContext serializerProvider) {
        jsonGenerator.writeString(cron.asString());
    }
}

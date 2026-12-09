package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.deser.std.StdDeserializer;
import tools.jackson.databind.ser.std.StdSerializer;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Les préférences Eclipse d'un job KNIME (lot L05). Le contrat les déclare en LISTE de chaînes
 * {@code "clé=valeur"} (ce qu'envoie la console), la classe du backend en table : sans ce pont, toute
 * création d'un job KNIME qui en portait sortait en 400 (tableau JSON vers une {@code Map}). Lues sous
 * les deux formes, écrites dans la forme du contrat.
 */
public final class KnimePreferencesJson {

    private KnimePreferencesJson() {
    }

    public static class Deserializer extends StdDeserializer<Map<String, String>> {

        public Deserializer() {
            super(Map.class);
        }

        @Override
        public Map<String, String> deserialize(JsonParser parser, DeserializationContext context) {
            JsonNode node = context.readTree(parser);
            Map<String, String> preferences = new LinkedHashMap<>();
            if (node == null || node.isNull()) {
                return preferences;
            }
            if (node.isArray()) {
                for (JsonNode item : node) {
                    String line = item.asString();
                    int equals = line.indexOf('=');
                    if (equals <= 0) {
                        return context.reportInputMismatch(this, "a KNIME preference is \"key=value\", got: %s", line);
                    }
                    preferences.put(line.substring(0, equals).trim(), line.substring(equals + 1));
                }
                return preferences;
            }
            if (node.isObject()) {
                for (Iterator<Map.Entry<String, JsonNode>> it = node.properties().iterator(); it.hasNext(); ) {
                    Map.Entry<String, JsonNode> entry = it.next();
                    preferences.put(entry.getKey(), entry.getValue().isNull() ? "" : entry.getValue().asString());
                }
                return preferences;
            }
            return context.reportInputMismatch(this, "KNIME preferences are a list of \"key=value\" strings");
        }
    }

    public static class Serializer extends StdSerializer<Map<String, String>> {

        @SuppressWarnings({"unchecked", "rawtypes"})
        public Serializer() {
            super((Class) Map.class);
        }

        @Override
        public void serialize(Map<String, String> value, JsonGenerator generator, SerializationContext context) {
            generator.writeStartArray();
            for (Map.Entry<String, String> entry : value.entrySet()) {
                generator.writeString(entry.getKey() + "=" + (entry.getValue() == null ? "" : entry.getValue()));
            }
            generator.writeEndArray();
        }
    }
}

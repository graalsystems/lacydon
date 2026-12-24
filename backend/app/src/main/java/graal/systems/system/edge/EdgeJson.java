package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON of the edge protocol: a bare {@link JsonMapper}, without the API's mixins (the messages are not
 * contract resources), which writes ordered maps as they are.
 */
final class EdgeJson {

    static final JsonMapper MAPPER = JsonMapper.builder().build();

    private EdgeJson() {
    }

    static byte[] write(Object value) {
        return MAPPER.writeValueAsBytes(value);
    }

    static String writeString(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    /** The JSON tree, or {@code null} if the bytes are not JSON. */
    static JsonNode read(byte[] bytes) {
        try {
            return MAPPER.readTree(bytes);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static JsonNode read(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (RuntimeException e) {
            return null;
        }
    }
}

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
 * Le JSON du protocole edge : un {@link JsonMapper} nu, sans les mixins de l'API (les messages ne sont
 * pas des ressources du contrat), qui écrit des cartes ordonnées telles quelles.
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

    /** L'arbre JSON, ou {@code null} si les octets ne sont pas du JSON. */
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

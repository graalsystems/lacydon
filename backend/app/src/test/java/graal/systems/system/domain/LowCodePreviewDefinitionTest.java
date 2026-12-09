package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** F2.4 (lot L07) : le DAG d'un aperçu = l'étape, ses ancêtres, et la tâche preview. */
class LowCodePreviewDefinitionTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static JsonNode dag() {
        return JSON.readTree("""
                {"id":"d","tasks":[
                  {"id":"a","type":"read","params":{}},
                  {"id":"b","type":"read","params":{}},
                  {"id":"j","type":"join","dependency":["a","b"],"params":{}},
                  {"id":"f","type":"filter","dependency":["j"],"params":{}},
                  {"id":"other","type":"read","params":{}},
                  {"id":"w","type":"write","dependency":["f"],"params":{}},
                  {"id":"w2","type":"write","dependency":["other"],"params":{}}]}""");
    }

    private static List<String> ids(JsonNode d) {
        List<String> ids = new ArrayList<>();
        d.path("tasks").forEach(t -> ids.add(t.path("id").asString()));
        return ids;
    }

    @Test
    @DisplayName("l'étape et ses ancêtres, dans l'ordre d'origine ; aucune écriture ; la tâche preview en dernier")
    void ancestorsOnly() {
        JsonNode d = LowCodePreviewManager.previewDefinition(dag(), "f", 50);
        assertThat(ids(d)).containsExactly("a", "b", "j", "f", "graal_preview");
        JsonNode preview = d.path("tasks").get(4);
        assertThat(preview.path("type").asString()).isEqualTo("preview");
        assertThat(preview.path("dependency").get(0).asString()).isEqualTo("f");
        assertThat(preview.path("params").path("limit").asInt()).isEqualTo(50);
        assertThat(ids(dag())).as("le DAG du job n'est pas modifié").contains("w", "w2");
    }

    @Test
    @DisplayName("une écriture s'aperçoit par ce qu'elle écrirait ; une étape inconnue est refusée")
    void writeAndUnknown() {
        assertThat(ids(LowCodePreviewManager.previewDefinition(dag(), "w", 10))).containsExactly("a", "b", "j", "f", "graal_preview");
        assertThat(ids(LowCodePreviewManager.previewDefinition(dag(), "other", 10))).containsExactly("other", "graal_preview");
        assertThatThrownBy(() -> LowCodePreviewManager.previewDefinition(dag(), "absente", 10))
                .isInstanceOf(InternalException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("PREVIEW_INVALID"));
    }
}

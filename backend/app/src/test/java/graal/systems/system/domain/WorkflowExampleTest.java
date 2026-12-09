// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.AgentTask;
import graal.systems.system.CatalogTask;
import graal.systems.system.Workflow;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * L'exemple de {@code docs/guides/workflows-exemple-complet.md} se lit avec le mapper de l'application (noms du
 * contrat, discriminant {@code type}) et passe la validation complète du graphe : la documentation ne ment pas.
 */
class WorkflowExampleTest {

    @Test
    @DisplayName("l'exemple documenté se désérialise et se valide ; ses niveaux sont ceux décrits")
    void documentedExampleIsValid() throws Exception {
        String doc = Files.readString(Path.of("../../docs/guides/workflows-exemple-complet.md"));
        String json = doc.substring(doc.indexOf("```json") + 7, doc.indexOf("```", doc.indexOf("```json") + 7));
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        Workflow workflow = builder.build().readValue(json, Workflow.class);
        WorkflowDag.checkWritable(workflow);
        WorkflowDag dag = WorkflowDag.of(workflow);
        assertThat(workflow.getInputs()).hasSize(2);
        assertThat(workflow.getMaxParallelTasks()).isEqualTo(4);
        assertThat(dag.task("qualite")).isInstanceOf(CatalogTask.class);
        assertThat(((AgentTask) dag.task("resume")).getOutputFormat()).isEqualTo("text");
        assertThat(dag.task("extract").getLock()).isEqualTo("dlt-client360");
        assertThat(dag.levels()).containsExactly(List.of("mocks-prets"), List.of("extract"), List.of("transform"), List.of("policies"),
                List.of("qualite", "lignage"), List.of("resume"), List.of("publier"), List.of("teams"));
        assertThat(WorkflowInputs.apply(workflow.getInputs(), List.of())).containsExactly("mode=delta", "sources=[\"boond\", \"pennylane\", \"entra\"]");
    }
}

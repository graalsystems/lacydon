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
 * The example of {@code docs/guides/workflows-full-example.md} is read with the application's mapper
 * (contract names, {@code type} discriminant) and passes the full validation of the graph: the documentation does
 * not lie.
 */
class WorkflowExampleTest {

    @Test
    @DisplayName("the documented example deserializes and validates; its levels are those described")
    void documentedExampleIsValid() throws Exception {
        String doc = Files.readString(Path.of("../../docs/guides/workflows-full-example.md"));
        String json = doc.substring(doc.indexOf("```json") + 7, doc.indexOf("```", doc.indexOf("```json") + 7));
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        Workflow workflow = builder.build().readValue(json, Workflow.class);
        WorkflowDag.checkWritable(workflow);
        WorkflowDag dag = WorkflowDag.of(workflow);
        assertThat(workflow.getInputs()).hasSize(2);
        assertThat(workflow.getMaxParallelTasks()).isEqualTo(4);
        assertThat(dag.task("quality")).isInstanceOf(CatalogTask.class);
        assertThat(((AgentTask) dag.task("resume")).getOutputFormat()).isEqualTo("text");
        assertThat(dag.task("extract").getLock()).isEqualTo("dlt-client360");
        assertThat(dag.levels()).containsExactly(List.of("mocks-prets"), List.of("extract"), List.of("transform"), List.of("policies"),
                List.of("quality", "lineage"), List.of("resume"), List.of("publish"), List.of("teams"));
        assertThat(WorkflowInputs.apply(workflow.getInputs(), List.of())).containsExactly("mode=delta", "sources=[\"boond\", \"pennylane\", \"entra\"]");
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

import graal.systems.core.json.SharedJacksonConfigurer;
import graal.systems.system.domain.WorkflowDag;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The providers of the {@code agent} step are FROZEN to {@code llm} and {@code a2a} (ADR 0102 §7, 2026-11-12;
 * criterion IND-4 of the independence of the two products, ADR 0082 §2): a provider is a public protocol, never
 * another product's private API. Adding a provider means changing this test, hence saying so in a review.
 *
 * <p>What the test holds, in four places that must say the same thing: the constant {@link AgentTask#PROVIDERS},
 * the constants of {@link AgentTask}, the enum of the {@code merged.yaml} contract, and validation
 * ({@link WorkflowDag}). The fifth, the executor, is covered by
 * {@code StepExecutorsTest#unknownProviderFailsNamed}.</p>
 */
class AgentProvidersTest {

    private static final Set<String> FROZEN = Set.of("llm", "a2a");

    @Test
    @DisplayName("AgentTask.PROVIDERS is exactly {llm, a2a}")
    void theSetIsFrozen() {
        assertThat(AgentTask.PROVIDERS).containsExactlyInAnyOrderElementsOf(FROZEN);
    }

    @Test
    @DisplayName("AgentTask declares no other provider constant")
    void noOtherProviderConstant() {
        Set<String> constants = Arrays.stream(AgentTask.class.getDeclaredFields())
                .filter(f -> Modifier.isStatic(f.getModifiers()) && Modifier.isFinal(f.getModifiers()) && f.getType() == String.class)
                .map(AgentProvidersTest::value)
                .collect(Collectors.toSet());
        assertThat(constants).containsExactlyInAnyOrderElementsOf(FROZEN);
    }

    @Test
    @DisplayName("the contract: AgentTask.provider enumerates exactly llm and a2a, and AgentTask carries no field of a third-party contract")
    @SuppressWarnings("unchecked")
    void theContractSaysTheSame() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = AgentProvidersTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            assertThat(in).as("merged.yaml on the classpath").isNotNull();
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) merged.get("components")).get("schemas");
        List<Object> allOf = (List<Object>) ((Map<String, Object>) schemas.get("AgentTask")).get("allOf");
        Map<String, Object> own = (Map<String, Object>) allOf.get(1);
        Map<String, Object> properties = (Map<String, Object>) own.get("properties");
        List<Object> providers = (List<Object>) ((Map<String, Object>) properties.get("provider")).get("enum");
        assertThat(providers).map(String::valueOf).containsExactlyInAnyOrderElementsOf(FROZEN);
        // The fields of a work item of a third-party product left the schema with their provider.
        assertThat(properties).doesNotContainKeys("agent_project", "agent_workflow", "title", "fields", "labels",
                "budget_usd", "accept_outcomes");
        assertThat(String.valueOf(own.get("description"))).doesNotContain("work item");
    }

    @Test
    @DisplayName("validation accepts llm and a2a, refuses any other provider and names it — on write as on launch")
    void theValidationSaysTheSame() {
        for (String provider : FROZEN) {
            WorkflowDag.checkWritable(workflow(agent(provider)));
            WorkflowDag.of(workflow(agent(provider)));
        }
        WorkflowDag.checkWritable(workflow(agent(null)));
        WorkflowDag.of(workflow(agent(null)));
        for (String other : List.of("platform_third", "LLM", "A2A", "", " a2a", "rest")) {
            String named = "unknown provider '" + other + "' (a2a, llm)";
            assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(agent(other)))).as("write, “%s”", other).hasMessageContaining(named);
            assertThatThrownBy(() -> WorkflowDag.of(workflow(agent(other)))).as("launch, '%s'", other).hasMessageContaining(named);
        }
    }

    @Test
    @DisplayName("a workflow written before the removal can be read back (fields of a third-party contract ignored), then refuses to launch, naming its provider")
    void aStoredWorkflowStillReadsThenFailsClosed() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        CoreJacksonConfigurer.configure(builder);
        JsonMapper mapper = builder.build();
        // The shape of a step written before 2026-11-12 by a provider now removed: its own fields
        // (project, workflow, title, fields, labels, budget, accepted outcomes) are no longer declared.
        String stored = "[{\"type\":\"agent\",\"name\":\"fix\",\"provider\":\"platform_third\",\"prompt\":\"Fix it\","
                + "\"connection_id\":\"c-1\",\"agent_project\":\"acme:data\",\"agent_workflow\":\"triage\",\"title\":\"t\","
                + "\"fields\":{\"k\":\"v\"},\"labels\":[\"x\"],\"budget_usd\":1.5,\"accept_outcomes\":[\"success\"]}]";
        List<Task> tasks = mapper.readValue(stored, new TypeReference<List<Task>>() {
        });
        assertThat(tasks).singleElement().isInstanceOfSatisfying(AgentTask.class, a -> {
            assertThat(a.getProvider()).isEqualTo("platform_third");
            assertThat(a.getConnectionId()).isEqualTo("c-1");
        });
        assertThat(mapper.writeValueAsString(tasks)).doesNotContain("agent_project", "budget_usd", "accept_outcomes");
        Workflow workflow = new Workflow();
        workflow.setId("wf");
        workflow.setTasks(tasks);
        assertThatThrownBy(() -> WorkflowDag.of(workflow))
                .hasMessageContaining("step 'fix': unknown provider 'platform_third' (a2a, llm)");
    }

    private static AgentTask agent(String provider) {
        AgentTask task = new AgentTask();
        task.setName("a");
        task.setProvider(provider);
        task.setPrompt("p");
        task.setConnectionId("c-1");
        return task;
    }

    private static Workflow workflow(Task task) {
        Workflow workflow = new Workflow();
        workflow.setId("wf");
        workflow.setTasks(List.of(task));
        return workflow;
    }

    private static String value(Field field) {
        try {
            return (String) field.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}

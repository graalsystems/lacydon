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
 * Les fournisseurs de l'étape {@code agent} sont FIGÉS à {@code llm} et {@code a2a} (ADR 0102 §7, 2026-11-12 ;
 * critère IND-4 de l'indépendance des deux produits, ADR 0082 §2) : un fournisseur est un protocole public, jamais
 * l'API privée d'un autre produit. Ajouter un fournisseur, c'est changer ce test, donc le dire dans une revue.
 *
 * <p>Ce que le test tient, en quatre endroits qui doivent dire la même chose : la constante {@link AgentTask#PROVIDERS},
 * les constantes de {@link AgentTask}, l'énumération du contrat {@code merged.yaml}, et la validation
 * ({@link WorkflowDag}). Le cinquième, l'exécuteur, est couvert par {@code StepExecutorsTest#unknownProviderFailsNamed}.</p>
 */
class AgentProvidersTest {

    private static final Set<String> FROZEN = Set.of("llm", "a2a");

    @Test
    @DisplayName("AgentTask.PROVIDERS vaut exactement {llm, a2a}")
    void theSetIsFrozen() {
        assertThat(AgentTask.PROVIDERS).containsExactlyInAnyOrderElementsOf(FROZEN);
    }

    @Test
    @DisplayName("AgentTask ne déclare aucune autre constante de fournisseur")
    void noOtherProviderConstant() {
        Set<String> constants = Arrays.stream(AgentTask.class.getDeclaredFields())
                .filter(f -> Modifier.isStatic(f.getModifiers()) && Modifier.isFinal(f.getModifiers()) && f.getType() == String.class)
                .map(AgentProvidersTest::value)
                .collect(Collectors.toSet());
        assertThat(constants).containsExactlyInAnyOrderElementsOf(FROZEN);
    }

    @Test
    @DisplayName("le contrat : AgentTask.provider énumère exactement llm et a2a, et AgentTask ne porte aucun champ d'un contrat tiers")
    @SuppressWarnings("unchecked")
    void theContractSaysTheSame() throws Exception {
        Map<String, Object> merged;
        try (InputStream in = AgentProvidersTest.class.getClassLoader().getResourceAsStream("merged.yaml")) {
            assertThat(in).as("merged.yaml sur le classpath").isNotNull();
            merged = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        }
        Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) merged.get("components")).get("schemas");
        List<Object> allOf = (List<Object>) ((Map<String, Object>) schemas.get("AgentTask")).get("allOf");
        Map<String, Object> own = (Map<String, Object>) allOf.get(1);
        Map<String, Object> properties = (Map<String, Object>) own.get("properties");
        List<Object> providers = (List<Object>) ((Map<String, Object>) properties.get("provider")).get("enum");
        assertThat(providers).map(String::valueOf).containsExactlyInAnyOrderElementsOf(FROZEN);
        // Les champs d'un work item d'un produit tiers sont sortis du schéma avec leur fournisseur.
        assertThat(properties).doesNotContainKeys("agent_project", "agent_workflow", "title", "fields", "labels",
                "budget_usd", "accept_outcomes");
        assertThat(String.valueOf(own.get("description"))).doesNotContain("work item");
    }

    @Test
    @DisplayName("la validation accepte llm et a2a, refuse tout autre fournisseur en le nommant — à l'écriture comme au lancement")
    void theValidationSaysTheSame() {
        for (String provider : FROZEN) {
            WorkflowDag.checkWritable(workflow(agent(provider)));
            WorkflowDag.of(workflow(agent(provider)));
        }
        WorkflowDag.checkWritable(workflow(agent(null)));
        WorkflowDag.of(workflow(agent(null)));
        for (String other : List.of("plateforme_tierce", "LLM", "A2A", "", " a2a", "rest")) {
            String named = "provider « " + other + " » inconnu (a2a, llm)";
            assertThatThrownBy(() -> WorkflowDag.checkWritable(workflow(agent(other)))).as("écriture, « %s »", other).hasMessageContaining(named);
            assertThatThrownBy(() -> WorkflowDag.of(workflow(agent(other)))).as("lancement, « %s »", other).hasMessageContaining(named);
        }
    }

    @Test
    @DisplayName("un workflow écrit avant le retrait se relit (champs d'un contrat tiers ignorés), puis refuse de se lancer en nommant son fournisseur")
    void aStoredWorkflowStillReadsThenFailsClosed() {
        JsonMapper.Builder builder = JsonMapper.builder();
        SharedJacksonConfigurer.configure(builder);
        CoreJacksonConfigurer.configure(builder);
        JsonMapper mapper = builder.build();
        // La forme d'une étape écrite avant le 2026-11-12 par un fournisseur aujourd'hui retiré : ses champs propres
        // (projet, workflow, titre, champs, étiquettes, budget, issues acceptées) ne sont plus déclarés.
        String stored = "[{\"type\":\"agent\",\"name\":\"fix\",\"provider\":\"plateforme_tierce\",\"prompt\":\"Corriger\","
                + "\"connection_id\":\"c-1\",\"agent_project\":\"acme:data\",\"agent_workflow\":\"triage\",\"title\":\"t\","
                + "\"fields\":{\"k\":\"v\"},\"labels\":[\"x\"],\"budget_usd\":1.5,\"accept_outcomes\":[\"success\"]}]";
        List<Task> tasks = mapper.readValue(stored, new TypeReference<List<Task>>() {
        });
        assertThat(tasks).singleElement().isInstanceOfSatisfying(AgentTask.class, a -> {
            assertThat(a.getProvider()).isEqualTo("plateforme_tierce");
            assertThat(a.getConnectionId()).isEqualTo("c-1");
        });
        assertThat(mapper.writeValueAsString(tasks)).doesNotContain("agent_project", "budget_usd", "accept_outcomes");
        Workflow workflow = new Workflow();
        workflow.setId("wf");
        workflow.setTasks(tasks);
        assertThatThrownBy(() -> WorkflowDag.of(workflow))
                .hasMessageContaining("étape « fix » : provider « plateforme_tierce » inconnu (a2a, llm)");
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

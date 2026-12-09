package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.modules.RuntimeCondition;
import graal.systems.app.modules.RuntimeFlagFallback;
import graal.systems.core.FeatureDisabledException;
import graal.systems.system.port.WorkspaceActivityInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.RootBeanDefinition;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Ce que {@link RuntimeFlagGate} retire au démarrage, et ce qu'il pose à la place (ADR 0107, lots 3 à 6), sans le vrai
 * contexte. Drapeau par drapeau, le vrai contexte est mesuré par {@code FeatureFlagsContractTest}.
 */
class RuntimeFlagGateTest {

    /** Un drapeau à l'exécution qui existe (l'index ne cite que des noms ; la porte lit ses propriétés). */
    static final String FLAG = "graal.system.mlflow-proxy.enabled";

    private static RuntimeFlagIndex.Entry flagged(String bean, Class<?> type, String... flags) {
        return new RuntimeFlagIndex.Entry(bean, type.getName(), Set.of(flags), List.of(), null);
    }

    private static DefaultListableBeanFactory factory(String... beans) {
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        for (String bean : beans) {
            factory.registerBeanDefinition(bean, new RootBeanDefinition(Object.class));
        }
        return factory;
    }

    private static RuntimeFlagGate gate(MockEnvironment environment) {
        RuntimeFlagGate gate = new RuntimeFlagGate();
        gate.setEnvironment(environment);
        return gate;
    }

    @Test
    @DisplayName("une définition fournie par un drapeau coupé est retirée ; par plusieurs, seulement s'ils le sont tous")
    void flaggedDefinitionsGoWhenAllTheirFlagsAreOff() {
        RuntimeFlagGate gate = gate(new MockEnvironment());
        assertThat(gate.reason(flagged("seul", Object.class, "a"), Set.of("a"))).isEqualTo("drapeau a");
        assertThat(gate.reason(flagged("partage", Object.class, "a", "b"), Set.of("a"))).isNull();
        assertThat(gate.reason(flagged("partage", Object.class, "a", "b"), Set.of("a", "b"))).startsWith("drapeau ");
        assertThat(gate.reason(flagged("actif", Object.class, "a"), Set.of())).isNull();
    }

    @Test
    @DisplayName("une @RuntimeCondition fausse retire la définition, avec la règle de @ConditionalOnProperty")
    void conditionsFollowConditionalOnProperty() {
        RuntimeFlagIndex.Condition edge = new RuntimeFlagIndex.Condition("graal.edge.enabled", "true", false, false);
        RuntimeFlagIndex.Condition liquibase = new RuntimeFlagIndex.Condition("graal.liquibase.enabled", "true", true, false);
        RuntimeFlagIndex.Condition stripe = new RuntimeFlagIndex.Condition("graal.billing.stripe.secret-key", "true", false, true);

        assertThat(edge.matches(new MockEnvironment())).isFalse();
        assertThat(edge.matches(new MockEnvironment().withProperty("graal.edge.enabled", "TRUE"))).isTrue();
        assertThat(liquibase.matches(new MockEnvironment())).isTrue();
        assertThat(liquibase.matches(new MockEnvironment().withProperty("graal.liquibase.enabled", "false"))).isFalse();
        assertThat(stripe.matches(new MockEnvironment().withProperty("graal.billing.stripe.secret-key", " "))).isFalse();
        assertThat(stripe.matches(new MockEnvironment().withProperty("graal.billing.stripe.secret-key", "<no value>"))).isFalse();
        assertThat(stripe.matches(new MockEnvironment().withProperty("graal.billing.stripe.secret-key", "sk_test"))).isTrue();

        RuntimeFlagIndex.Entry entry = new RuntimeFlagIndex.Entry("edge", "", Set.of(), List.of(edge), null);
        assertThat(gate(new MockEnvironment()).reason(entry, Set.of())).isEqualTo("condition graal.edge.enabled=true fausse");
    }

    @Test
    @DisplayName("un bouchon écrit à la main n'existe que si son drapeau est coupé")
    void fallbacksLiveOnlyWhileTheirFlagIsOff() {
        RuntimeFlagIndex.Entry fallback = new RuntimeFlagIndex.Entry("bouchon", "", Set.of(), List.of(), "a");
        RuntimeFlagGate gate = gate(new MockEnvironment());
        assertThat(gate.reason(fallback, Set.of())).isEqualTo("bouchon de a, drapeau actif");
        assertThat(gate.reason(fallback, Set.of("a"))).isNull();
    }

    @Test
    @DisplayName("l'index se lit dans les métadonnées : @RuntimeCondition de méthode ou de classe, @RuntimeFlagFallback")
    void annotationsAreReadFromDefinitions() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(Guarded.class, Unguarded.class);
            context.refresh();
            Map<String, RuntimeFlagIndex.Entry> entries = RuntimeFlagIndex.annotations(context.getBeanFactory()).entries();

            assertThat(entries.get("conditioned").conditions()).extracting(RuntimeFlagIndex.Condition::property)
                    .containsExactly("demo.method");
            assertThat(entries.get("inherited").conditions()).extracting(RuntimeFlagIndex.Condition::property)
                    .containsExactly("demo.class");
            assertThat(entries.get("fallback").fallbackOf()).isEqualTo(FLAG);
            assertThat(entries).doesNotContainKey("free");
        }
    }

    @Test
    @DisplayName("l'index s'écrit et se relit à l'identique (la ressource du build AOT)")
    void theIndexRoundTrips() {
        RuntimeFlagIndex index = new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "x", new RuntimeFlagIndex.Entry("x", "java.lang.Object", new java.util.LinkedHashSet<>(List.of("a", "b")),
                        List.of(new RuntimeFlagIndex.Condition("p", "true", true, false)), null),
                "y", new RuntimeFlagIndex.Entry("y", "", Set.of(), List.of(), "c"))));

        RuntimeFlagIndex read = RuntimeFlagIndex.read(index.write());

        assertThat(read.entries()).isEqualTo(index.entries());
    }

    @Test
    @DisplayName("au démarrage : retrait des définitions d'un drapeau coupé, et un bouchon 501 sur chaque port orphelin")
    void theGateRemovesAndStubs() {
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory("coupe", "garde");
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "coupe", flagged("coupe", ActivityAdapter.class, FLAG)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("coupe")).isFalse();
        assertThat(factory.containsBeanDefinition("garde")).isTrue();
        assertThat(gate.removed()).containsEntry("coupe", "drapeau " + FLAG);
        assertThat(gate.stubs()).containsEntry(WorkspaceActivityInputPort.class.getName(), "system.mlflow-proxy");
        WorkspaceActivityInputPort stub = factory.getBean(WorkspaceActivityInputPort.class);
        assertThatThrownBy(() -> stub.touch("t", "w").block()).isInstanceOf(FeatureDisabledException.class);
    }

    /** Un second adaptateur du même port, hors de tout drapeau. */
    abstract static class OtherActivityAdapter implements WorkspaceActivityInputPort {
    }

    @Test
    @DisplayName("un port encore fourni par un autre adaptateur n'a PAS de bouchon : une liste du port ne voit que le vrai")
    void aPortStillProvidedElsewhereGetsNoStub() {
        // Dette 4b de la reprise (2026-11-07) : un consommateur en LISTE verrait-il le bouchon à côté du vrai
        // adaptateur ? Non, par construction : le bouchon n'est posé que sur un port que plus AUCUNE définition ne fournit.
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory("coupe");
        RootBeanDefinition autre = new RootBeanDefinition(Object.class);
        autre.setTargetType(OtherActivityAdapter.class); // la porte lit les types RÉELS des définitions restantes
        factory.registerBeanDefinition("autre", autre);
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "coupe", flagged("coupe", ActivityAdapter.class, FLAG),
                "autre", flagged("autre", OtherActivityAdapter.class)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("coupe")).isFalse();
        assertThat(factory.containsBeanDefinition("autre")).isTrue();
        assertThat(gate.stubs()).doesNotContainKey(WorkspaceActivityInputPort.class.getName());
    }

    @Test
    @DisplayName("drapeau coupé : le bouchon écrit à la main reste, et ses ports sont nommés sous la fonction du drapeau")
    void aHandWrittenFallbackOfACutFlagIsKeptAndNamed() {
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory();
        RootBeanDefinition bouchon = new RootBeanDefinition(Object.class);
        bouchon.setTargetType(ActivityAdapter.class);
        factory.registerBeanDefinition("bouchon", bouchon);
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "bouchon", new RuntimeFlagIndex.Entry("bouchon", "", Set.of(), List.of(), FLAG)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("bouchon")).isTrue();
        assertThat(gate.fallbacks()).containsEntry(WorkspaceActivityInputPort.class.getName(), "system.mlflow-proxy");
        assertThat(gate.stubs()).isEmpty();
    }

    @Test
    @DisplayName("drapeau actif : rien n'est retiré")
    void nothingMovesWhenTheFlagIsOn() {
        DefaultListableBeanFactory factory = factory("coupe");
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "coupe", flagged("coupe", ActivityAdapter.class, FLAG)))));
        gate.setEnvironment(new MockEnvironment());

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("coupe")).isTrue();
        assertThat(gate.removed()).isEmpty();
    }

    /** La porte, avec un index donné (au lieu de l'analyse des vraies configurations). */
    static final class IndexedGate extends RuntimeFlagGate {
        private final RuntimeFlagIndex index;

        IndexedGate(RuntimeFlagIndex index) {
            this.index = index;
        }

        @Override
        RuntimeFlagIndex index(org.springframework.beans.factory.config.ConfigurableListableBeanFactory factory, boolean flagsNeeded) {
            return this.index;
        }
    }

    static final class ActivityAdapter implements WorkspaceActivityInputPort {
        @Override
        public Mono<Void> touch(String tenantId, String workspaceId) {
            return Mono.empty();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @RuntimeCondition(name = "demo.class")
    static class Guarded {
        @Bean
        Object inherited() {
            return new Object();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Unguarded {
        @Bean
        @RuntimeCondition(name = "demo.method")
        Object conditioned() {
            return new Object();
        }

        @Bean
        @RuntimeFlagFallback(FLAG)
        Object fallback() {
            return new Object();
        }

        @Bean
        Object free() {
            return new Object();
        }
    }
}

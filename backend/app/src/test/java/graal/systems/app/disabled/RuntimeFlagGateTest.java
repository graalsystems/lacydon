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
 * What {@link RuntimeFlagGate} removes at startup, and what it sets instead (ADR 0107, lots 3 to 6), without the real
 * context. Flag by flag, the real context is measured by {@code FeatureFlagsContractTest}.
 */
class RuntimeFlagGateTest {

    /** A runtime flag that exists (the index only lists names; the gate reads its properties). */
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
    @DisplayName("a definition provided by a disabled flag is removed; by several, only if they all are")
    void flaggedDefinitionsGoWhenAllTheirFlagsAreOff() {
        RuntimeFlagGate gate = gate(new MockEnvironment());
        assertThat(gate.reason(flagged("single", Object.class, "a"), Set.of("a"))).isEqualTo("flag a");
        assertThat(gate.reason(flagged("shared", Object.class, "a", "b"), Set.of("a"))).isNull();
        assertThat(gate.reason(flagged("shared", Object.class, "a", "b"), Set.of("a", "b"))).startsWith("flag ");
        assertThat(gate.reason(flagged("active", Object.class, "a"), Set.of())).isNull();
    }

    @Test
    @DisplayName("a false @RuntimeCondition removes the definition, with the rule of @ConditionalOnProperty")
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
        assertThat(gate(new MockEnvironment()).reason(entry, Set.of())).isEqualTo("condition graal.edge.enabled=true false");
    }

    @Test
    @DisplayName("a hand-written stub exists only if its flag is off")
    void fallbacksLiveOnlyWhileTheirFlagIsOff() {
        RuntimeFlagIndex.Entry fallback = new RuntimeFlagIndex.Entry("stub", "", Set.of(), List.of(), "a");
        RuntimeFlagGate gate = gate(new MockEnvironment());
        assertThat(gate.reason(fallback, Set.of())).isEqualTo("stub of a, flag enabled");
        assertThat(gate.reason(fallback, Set.of("a"))).isNull();
    }

    @Test
    @DisplayName("the index is read from the metadata: method or class @RuntimeCondition, @RuntimeFlagFallback")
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
    @DisplayName("the index is written and read back identically (the AOT build resource)")
    void theIndexRoundTrips() {
        RuntimeFlagIndex index = new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "x", new RuntimeFlagIndex.Entry("x", "java.lang.Object", new java.util.LinkedHashSet<>(List.of("a", "b")),
                        List.of(new RuntimeFlagIndex.Condition("p", "true", true, false)), null),
                "y", new RuntimeFlagIndex.Entry("y", "", Set.of(), List.of(), "c"))));

        RuntimeFlagIndex read = RuntimeFlagIndex.read(index.write());

        assertThat(read.entries()).isEqualTo(index.entries());
    }

    @Test
    @DisplayName("at startup: removal of the definitions of a disabled flag, and a 501 stub on each orphan port")
    void theGateRemovesAndStubs() {
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory("cut", "kept");
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "cut", flagged("cut", ActivityAdapter.class, FLAG)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("cut")).isFalse();
        assertThat(factory.containsBeanDefinition("kept")).isTrue();
        assertThat(gate.removed()).containsEntry("cut", "flag " + FLAG);
        assertThat(gate.stubs()).containsEntry(WorkspaceActivityInputPort.class.getName(), "system.mlflow-proxy");
        WorkspaceActivityInputPort stub = factory.getBean(WorkspaceActivityInputPort.class);
        assertThatThrownBy(() -> stub.touch("t", "w").block()).isInstanceOf(FeatureDisabledException.class);
    }

    /** A second adapter of the same port, outside any flag. */
    abstract static class OtherActivityAdapter implements WorkspaceActivityInputPort {
    }

    @Test
    @DisplayName("a port still provided by another adapter has NO stub: a list of the port sees only the real one")
    void aPortStillProvidedElsewhereGetsNoStub() {
        // Debt 4b of the resumption (2026-11-07): would a LIST consumer see the stub next to the real
        // adapter? No, by construction: the stub is only set on a port that NO definition provides anymore.
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory("cut");
        RootBeanDefinition another = new RootBeanDefinition(Object.class);
        another.setTargetType(OtherActivityAdapter.class); // the gate reads the REAL types of the remaining definitions
        factory.registerBeanDefinition("other", another);
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "cut", flagged("cut", ActivityAdapter.class, FLAG),
                "other", flagged("other", OtherActivityAdapter.class)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("cut")).isFalse();
        assertThat(factory.containsBeanDefinition("other")).isTrue();
        assertThat(gate.stubs()).doesNotContainKey(WorkspaceActivityInputPort.class.getName());
    }

    @Test
    @DisplayName("flag off: the hand-written stub remains, and its ports are named under the flag's feature")
    void aHandWrittenFallbackOfACutFlagIsKeptAndNamed() {
        MockEnvironment environment = new MockEnvironment().withProperty(FLAG, "false");
        DefaultListableBeanFactory factory = factory();
        RootBeanDefinition stubAdapter = new RootBeanDefinition(Object.class);
        stubAdapter.setTargetType(ActivityAdapter.class);
        factory.registerBeanDefinition("stub", stubAdapter);
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "stub", new RuntimeFlagIndex.Entry("stub", "", Set.of(), List.of(), FLAG)))));
        gate.setEnvironment(environment);

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("stub")).isTrue();
        assertThat(gate.fallbacks()).containsEntry(WorkspaceActivityInputPort.class.getName(), "system.mlflow-proxy");
        assertThat(gate.stubs()).isEmpty();
    }

    @Test
    @DisplayName("flag on: nothing is removed")
    void nothingMovesWhenTheFlagIsOn() {
        DefaultListableBeanFactory factory = factory("cut");
        RuntimeFlagGate gate = new IndexedGate(new RuntimeFlagIndex(new java.util.TreeMap<>(Map.of(
                "cut", flagged("cut", ActivityAdapter.class, FLAG)))));
        gate.setEnvironment(new MockEnvironment());

        gate.postProcessBeanDefinitionRegistry(factory);

        assertThat(factory.containsBeanDefinition("cut")).isTrue();
        assertThat(gate.removed()).isEmpty();
    }

    /** The gate, with a given index (instead of the analysis of the real configurations). */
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

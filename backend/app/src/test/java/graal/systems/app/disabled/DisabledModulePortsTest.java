package graal.systems.app.disabled;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.FeatureDisabledException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What a {@link DisabledModulePorts} stub answers, and when a flag is disabled. The
 * behavior in the real context, flag by flag, is measured by
 * {@code FeatureFlagsContractTest}; here, the rules, without starting anything.
 */
class DisabledModulePortsTest {

    /** A port of common shape: reactive, support question, default method, blocking method. */
    interface Port {

        Mono<String> one(String id);

        Flux<String> many();

        CompletionStage<String> later();

        boolean isSupported(String tenant);

        boolean supportsType(String type);

        boolean exists(String id);

        String plain();

        default Mono<String> viaDefault() {
            return one("defaut");
        }
    }

    private final Port stub = (Port) DisabledModulePorts.stub(Port.class, "demo.module");

    @Test
    @DisplayName("Mono, Flux, CompletionStage: the feature_disabled error, with the name of the feature")
    void reactiveMethodsFailWithFeatureDisabled() {
        assertThatThrownBy(() -> this.stub.one("x").block())
                .isInstanceOf(FeatureDisabledException.class)
                .extracting(t -> ((FeatureDisabledException) t).getFeature()).isEqualTo("demo.module");
        assertThatThrownBy(() -> this.stub.many().blockLast()).isInstanceOf(FeatureDisabledException.class);
        assertThat(((CompletableFuture<String>) this.stub.later())).isCompletedExceptionally();
    }

    @Test
    @DisplayName("isSupported… and supports…: yes — it is the stub that answers for the tenant")
    void supportQuestionsAnswerYes() {
        assertThat(this.stub.isSupported("t")).isTrue();
        assertThat(this.stub.supportsType("t")).isTrue();
    }

    @Test
    @DisplayName("any other method throws feature_disabled, even a boolean question")
    void everyOtherMethodThrows() {
        assertThatThrownBy(() -> this.stub.exists("x")).isInstanceOf(FeatureDisabledException.class);
        assertThatThrownBy(this.stub::plain).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("a default method runs, and lands on the stub")
    void defaultMethodsRunAndReachTheStub() {
        assertThatThrownBy(() -> this.stub.viaDefault().block()).isInstanceOf(FeatureDisabledException.class);
    }

    /** A default method INHERITED from a parent interface (case of RbacService: 2026-11-07, native image). */
    interface Parent {
        Mono<String> base();

        default Mono<String> inherited() {
            return base();
        }
    }

    interface Child extends Parent {
    }

    @Test
    @DisplayName("a default method inherited from a parent interface runs too, and lands on the stub")
    void inheritedDefaultMethodsRunAndReachTheStub() {
        Child child = (Child) DisabledModulePorts.stub(Child.class, "demo.module");
        assertThatThrownBy(() -> child.inherited().block()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("equals, hashCode, toString: those of an object, toString names the disabled feature")
    void objectMethodsBehave() {
        assertThat(this.stub).isEqualTo(this.stub);
        assertThat(this.stub.hashCode()).isEqualTo(System.identityHashCode(this.stub));
        assertThat(this.stub.toString()).contains("501 feature_disabled demo.module");
    }

    @Test
    @DisplayName("a flag is turned off by a value other than true, not by its absence; a cascade by one of its names")
    void aFlagIsDisabledByAnyValueButTrue() {
        DisabledModulePorts.Flag flag = new DisabledModulePorts.Flag(
                List.of("graal.a.b.enabled", "graal.foundation.enabled"), List.of());

        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment())).isNull();
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.a.b.enabled", "TRUE"))).isNull();
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.a.b.enabled", "false"))).isEqualTo("graal.a.b.enabled");
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.foundation.enabled", "no"))).isEqualTo("graal.foundation.enabled");
        assertThat(DisabledModulePorts.Flag.feature("graal.billing.domain.enabled")).isEqualTo("billing.domain");
    }

    @Test
    @DisplayName("the flags are read in the five *Module, each with at least one configuration")
    void theFlagsAreReadFromTheModules() {
        List<DisabledModulePorts.Flag> flags = DisabledModulePorts.flags();
        List<RuntimeFlags.Flag> runtime = RuntimeFlags.flags();

        // Native workstream (ADR 0107): the flags are split between those that remove their configuration
        // (@ConditionalOnProperty, read here) and those decided at runtime (@RuntimeFlag). The TOTAL does not go down,
        // and no flag is in both regimes.
        assertThat(flags.size() + runtime.size()).isGreaterThanOrEqualTo(53);
        // Lots 3 to 6 (2026-11-05): no module flag is frozen at build time anymore. The three foundation flags
        // (shared.common, shared.jdbc-core, shared.netty-common) are no longer flags: 56 instead of 59.
        assertThat(flags).as("flags still in @ConditionalOnProperty").isEmpty();
        assertThat(runtime).hasSizeGreaterThanOrEqualTo(56);
        assertThat(flags.stream().map(f -> f.properties().get(0)))
                .doesNotContainAnyElementsOf(runtime.stream().map(RuntimeFlags.Flag::name).toList());
        assertThat(flags).allSatisfy(flag -> {
            assertThat(flag.properties()).isNotEmpty().allSatisfy(p -> assertThat(p).startsWith("graal.").endsWith(".enabled"));
            assertThat(flag.configurations()).isNotEmpty();
        });
        assertThat(runtime).allSatisfy(flag -> {
            assertThat(flag.properties()).isNotEmpty().allSatisfy(p -> assertThat(p).startsWith("graal.").endsWith(".enabled"));
            assertThat(flag.configurations()).isNotEmpty();
        });
    }
}

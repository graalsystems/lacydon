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
 * Ce que repond un bouchon de {@link DisabledModulePorts}, et quand un drapeau est coupe. Le
 * comportement dans le vrai contexte, drapeau par drapeau, est mesure par
 * {@code FeatureFlagsContractTest} ; ici, les regles, sans demarrer quoi que ce soit.
 */
class DisabledModulePortsTest {

    /** Un port de forme courante : reactif, question de support, methode par defaut, methode bloquante. */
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
    @DisplayName("Mono, Flux, CompletionStage : l'erreur feature_disabled, avec le nom de la fonction")
    void reactiveMethodsFailWithFeatureDisabled() {
        assertThatThrownBy(() -> this.stub.one("x").block())
                .isInstanceOf(FeatureDisabledException.class)
                .extracting(t -> ((FeatureDisabledException) t).getFeature()).isEqualTo("demo.module");
        assertThatThrownBy(() -> this.stub.many().blockLast()).isInstanceOf(FeatureDisabledException.class);
        assertThat(((CompletableFuture<String>) this.stub.later())).isCompletedExceptionally();
    }

    @Test
    @DisplayName("isSupported… et supports… : oui — c'est le bouchon qui repond pour le locataire")
    void supportQuestionsAnswerYes() {
        assertThat(this.stub.isSupported("t")).isTrue();
        assertThat(this.stub.supportsType("t")).isTrue();
    }

    @Test
    @DisplayName("toute autre methode leve feature_disabled, meme une question booleenne")
    void everyOtherMethodThrows() {
        assertThatThrownBy(() -> this.stub.exists("x")).isInstanceOf(FeatureDisabledException.class);
        assertThatThrownBy(this.stub::plain).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("une methode par defaut s'execute, et tombe sur le bouchon")
    void defaultMethodsRunAndReachTheStub() {
        assertThatThrownBy(() -> this.stub.viaDefault().block()).isInstanceOf(FeatureDisabledException.class);
    }

    /** Une methode par defaut HERITEE d'une interface mere (cas de RbacService : 2026-11-07, image native). */
    interface Parent {
        Mono<String> base();

        default Mono<String> inherited() {
            return base();
        }
    }

    interface Child extends Parent {
    }

    @Test
    @DisplayName("une methode par defaut heritee d'une interface mere s'execute aussi, et tombe sur le bouchon")
    void inheritedDefaultMethodsRunAndReachTheStub() {
        Child child = (Child) DisabledModulePorts.stub(Child.class, "demo.module");
        assertThatThrownBy(() -> child.inherited().block()).isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    @DisplayName("equals, hashCode, toString : ceux d'un objet, toString dit la fonction coupee")
    void objectMethodsBehave() {
        assertThat(this.stub).isEqualTo(this.stub);
        assertThat(this.stub.hashCode()).isEqualTo(System.identityHashCode(this.stub));
        assertThat(this.stub.toString()).contains("501 feature_disabled demo.module");
    }

    @Test
    @DisplayName("un drapeau est coupe par une valeur autre que true, pas par son absence ; une cascade par l'un de ses noms")
    void aFlagIsDisabledByAnyValueButTrue() {
        DisabledModulePorts.Flag flag = new DisabledModulePorts.Flag(
                List.of("graal.a.b.enabled", "graal.socle.enabled"), List.of());

        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment())).isNull();
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.a.b.enabled", "TRUE"))).isNull();
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.a.b.enabled", "false"))).isEqualTo("graal.a.b.enabled");
        assertThat(DisabledModulePorts.disablingProperty(flag, new MockEnvironment()
                .withProperty("graal.socle.enabled", "non"))).isEqualTo("graal.socle.enabled");
        assertThat(DisabledModulePorts.Flag.feature("graal.billing.domain.enabled")).isEqualTo("billing.domain");
    }

    @Test
    @DisplayName("les drapeaux sont lus dans les cinq *Module, chacun avec au moins une configuration")
    void theFlagsAreReadFromTheModules() {
        List<DisabledModulePorts.Flag> flags = DisabledModulePorts.flags();
        List<RuntimeFlags.Flag> runtime = RuntimeFlags.flags();

        // Chantier natif (ADR 0107) : les drapeaux se partagent entre ceux qui retirent leur configuration
        // (@ConditionalOnProperty, lus ici) et ceux décidés à l'exécution (@RuntimeFlag). Le TOTAL ne baisse pas,
        // et aucun drapeau n'est dans les deux régimes.
        assertThat(flags.size() + runtime.size()).isGreaterThanOrEqualTo(53);
        // Lots 3 à 6 (2026-11-05) : plus aucun drapeau de module n'est figé au build. Les trois drapeaux du socle
        // (shared.common, shared.jdbc-core, shared.netty-common) ne sont plus des drapeaux : 56 au lieu de 59.
        assertThat(flags).as("drapeaux encore en @ConditionalOnProperty").isEmpty();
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

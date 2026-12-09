package graal.systems.system.timeline.local;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code Mono.just(null)} — correctif obligatoire du plan ({@code docs/plan-relance.md} §2).
 *
 * <p>Les 21 methodes de ce bouchon rendaient {@code Mono.just(null).then()}.
 * {@code Mono.just(null)} leve un {@code NullPointerException} <strong>a la construction</strong>,
 * pas a la souscription : l'exception part depuis la pile de l'appelant, avant tout operateur
 * reactif, donc aucun {@code onErrorResume} en aval ne la rattrape. Et ces methodes sont appelees
 * en effet de bord a chaque creation de run, de projet ou de bucket.</p>
 *
 * <p>Le test appelle <strong>toutes</strong> les methodes qui rendent un {@code Mono}, par
 * reflexion, avec des arguments nuls : il n'y a rien a enumerer a la main, et une 22e methode
 * ajoutee demain est couverte d'office.</p>
 */
class R2dbcActivityRepositoryAdapterImplTest {

    private final R2dbcActivityRepositoryAdapterImpl adapter = new R2dbcActivityRepositoryAdapterImpl(null);

    @Test
    @DisplayName("aucune methode ne leve, toutes completent a vide")
    void everyMethodCompletesEmpty() {
        List<Method> monoMethods = new ArrayList<>();
        for (Method method : R2dbcActivityRepositoryAdapterImpl.class.getDeclaredMethods()) {
            if (Mono.class.isAssignableFrom(method.getReturnType())
                    && !method.isSynthetic()
                    && java.lang.reflect.Modifier.isPublic(method.getModifiers())) {
                monoMethods.add(method);
            }
        }

        assertThat(monoMethods)
                .as("methodes du bouchon qui rendent un Mono")
                .hasSizeGreaterThanOrEqualTo(21);

        List<String> broken = new ArrayList<>();
        for (Method method : monoMethods) {
            Object[] arguments = new Object[method.getParameterCount()];
            try {
                Mono<?> mono = (Mono<?>) method.invoke(this.adapter, arguments);
                StepVerifier.create(mono).verifyComplete();
            } catch (Throwable t) {
                broken.add(method.getName() + " -> " + rootCause(t));
            }
        }

        assertThat(broken).as("methodes qui levent au lieu de ne rien faire").isEmpty();
    }

    private static String rootCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }
}

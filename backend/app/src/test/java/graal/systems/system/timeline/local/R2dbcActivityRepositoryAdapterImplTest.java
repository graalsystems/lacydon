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
 * {@code Mono.just(null)} — mandatory fix of the plan ({@code docs/relaunch-plan.md} §2).
 *
 * <p>The 21 methods of this stub returned {@code Mono.just(null).then()}.
 * {@code Mono.just(null)} raises a {@code NullPointerException} <strong>at construction</strong>,
 * not at subscription: the exception leaves from the caller's stack, before any reactive
 * operator, so no downstream {@code onErrorResume} catches it. And these methods are called
 * as side effects on every creation of a run, project or bucket.</p>
 *
 * <p>The test calls <strong>all</strong> the methods that return a {@code Mono}, by
 * reflection, with null arguments: there is nothing to enumerate by hand, and a 22nd method
 * added tomorrow is covered automatically.</p>
 */
class R2dbcActivityRepositoryAdapterImplTest {

    private final R2dbcActivityRepositoryAdapterImpl adapter = new R2dbcActivityRepositoryAdapterImpl(null);

    @Test
    @DisplayName("no method throws, all complete empty")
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
                .as("stub methods that return a Mono")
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

        assertThat(broken).as("methods that throw instead of doing nothing").isEmpty();
    }

    private static String rootCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }
}

package graal.systems.ai;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.core.publisher.Mono;

/**
 * Le refus qu'une politique d'agent oppose PENDANT le traitement d'une requête (garde-fous de calcul, au lancement
 * d'un run), que le filtre des agents ({@code AgentPolicyWebFilter}) lit à la fin pour écrire la ligne du fil des
 * appels avec le BON code ({@code denied}, {@code AGENT_*}) plutôt qu'un {@code allowed} suivi d'un 403.
 *
 * <p>Une instance par requête, posée dans le contexte Reactor par le filtre ({@link #KEY}). Hors d'une requête
 * HTTP, {@link #note} ne fait rien.</p>
 */
public final class AgentDenialTrail {

    public static final String KEY = AgentDenialTrail.class.getName();

    public record Denial(String code, String message, int status) {
    }

    private volatile Denial denial;

    /** Le premier refus de la requête, ou {@code null}. */
    public Denial denial() {
        return this.denial;
    }

    public static Mono<Void> note(String code, String message, int status) {
        return Mono.deferContextual(context -> {
            context.<AgentDenialTrail>getOrEmpty(KEY).ifPresent(trail -> {
                if (trail.denial == null) {
                    trail.denial = new Denial(code, message, status);
                }
            });
            return Mono.empty();
        });
    }
}

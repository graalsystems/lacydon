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
 * The refusal that an agent policy raises WHILE a request is being processed (compute guardrails, when a run
 * is launched), which the agent filter ({@code AgentPolicyWebFilter}) reads at the end to write the line of the
 * call feed with the RIGHT code ({@code denied}, {@code AGENT_*}) rather than an {@code allowed} followed by a
 * 403.
 *
 * <p>One instance per request, placed in the Reactor context by the filter ({@link #KEY}). Outside an HTTP
 * request, {@link #note} does nothing.</p>
 */
public final class AgentDenialTrail {

    public static final String KEY = AgentDenialTrail.class.getName();

    public record Denial(String code, String message, int status) {
    }

    private volatile Denial denial;

    /** The first refusal of the request, or {@code null}. */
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

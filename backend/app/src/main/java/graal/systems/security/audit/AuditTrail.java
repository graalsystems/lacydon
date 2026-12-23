package graal.systems.security.audit;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.Scope;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * What the action audit log (R2.4) learns DURING the processing of a request, and which
 * the single write point ({@code graal.systems.app.audit.AuditActionWebFilter}) reads at the end.
 *
 * <p>One instance per request, put into the Reactor context by the filter
 * ({@link #KEY}). RBAC ({@code AbstractRbacService}) records its <strong>refusal</strong> there — the
 * required permission and the targeted resource — just before raising {@code UNAUTHORIZED}. The filter
 * only sees the HTTP status (a refusal goes out as 403 since debt 13; 400 before 2026-10-02): without
 * this note, an RBAC refusal could not be told apart from an invalid body.</p>
 *
 * <p>Outside an HTTP request (a bridge, a watcher, a unit test), there is no instance in
 * the context: {@link #markDenied} does nothing.</p>
 */
public final class AuditTrail {

    /** The key of the Reactor context. */
    public static final String KEY = AuditTrail.class.getName();

    /** The first RBAC refusal of the request: the required permission and the targeted resource. */
    public record Denial(String permission, String resourceType, String resourceId) {
    }

    /**
     * The actor of a request that the security chain leaves ANONYMOUS because it authenticates itself (ADR 0121:
     * a tenant's SCIM server, authenticated by its token): set by the handler AFTER its check, it causes
     * the log line to be written under this actor's name. Never read from a header.
     */
    public record Actor(String tenantId, String principalType, String principalName, String actor) {
    }

    private volatile Denial denial;
    private volatile Actor actor;
    private volatile String externalRef;

    /** The first noted refusal, or {@code null}. */
    public Denial denial() {
        return this.denial;
    }

    /** Records a refusal; only the first one counts (it is the one that stopped the request). */
    public void deny(String permission, String resourceType, String resourceId) {
        if (this.denial == null) {
            this.denial = new Denial(permission, resourceType, resourceId);
        }
    }

    /** The actor verified by the handler, or {@code null}. */
    public Actor actor() {
        return this.actor;
    }

    /** The external reference recorded by the handler (the one the caller set when launching a run), or {@code null}. */
    public String externalRef() {
        return this.externalRef;
    }

    /**
     * Records, in the log of the current request if there is one, the external reference that the caller set (run
     * launch): it is written into the audit line. Throws nothing and blocks nothing: an empty {@code Mono}.
     */
    public static Mono<Void> markExternalRef(String externalRef) {
        return Mono.deferContextual(context -> {
            if (externalRef != null) {
                context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> trail.externalRef = externalRef);
            }
            return Mono.empty();
        });
    }

    /**
     * Records, in the log of the current request if there is one, the actor that the handler has just
     * authenticated itself. Throws nothing and blocks nothing: an empty {@code Mono}.
     */
    public static Mono<Void> markActor(Actor actor) {
        return Mono.deferContextual(context -> {
            context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> trail.actor = actor);
            return Mono.empty();
        });
    }

    /**
     * Records, in the log of the current request if there is one, a POLICY refusal (not an RBAC one): the
     * line is written {@code DENIED}, the action deduced from the path. Throws nothing and blocks nothing: an empty
     * {@code Mono}.
     */
    public static Mono<Void> markRefused() {
        return Mono.deferContextual(context -> {
            context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> trail.deny(null, null, null));
            return Mono.empty();
        });
    }

    /**
     * Records, in the log of the current request if there is one, the refusal of the {@code scopes}.
     * Throws nothing and blocks nothing: an empty {@code Mono}.
     */
    public static Mono<Void> markDenied(List<Scope> scopes) {
        return Mono.deferContextual(context -> {
            context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> {
                if (scopes != null && !scopes.isEmpty()) {
                    Scope scope = scopes.getFirst();
                    trail.deny(scope.getPermission(), scope.getType(), scope.getId());
                }
            });
            return Mono.empty();
        });
    }
}

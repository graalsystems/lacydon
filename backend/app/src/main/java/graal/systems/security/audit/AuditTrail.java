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
 * Ce que le journal d'audit des actions (R2.4) apprend PENDANT le traitement d'une requete, et que
 * le point d'ecriture unique ({@code graal.systems.app.audit.AuditActionWebFilter}) lit a la fin.
 *
 * <p>Une instance par requete, posee dans le contexte Reactor par le filtre
 * ({@link #KEY}). Le RBAC ({@code AbstractRbacService}) y note son <strong>refus</strong> — le
 * droit exige et la ressource visee — juste avant de lever {@code UNAUTHORIZED}. Le filtre ne
 * voit que le statut HTTP (un refus sort en 403 depuis la dette 13 ; 400 avant le 2026-10-02) : sans
 * cette note, un refus RBAC ne se distinguerait pas d'un corps invalide.</p>
 *
 * <p>Hors d'une requete HTTP (un pont, un watcher, un test unitaire), il n'y a pas d'instance dans
 * le contexte : {@link #markDenied} ne fait rien.</p>
 */
public final class AuditTrail {

    /** La cle du contexte Reactor. */
    public static final String KEY = AuditTrail.class.getName();

    /** Le premier refus RBAC de la requete : le droit exige et la ressource visee. */
    public record Denial(String permission, String resourceType, String resourceId) {
    }

    /**
     * L'acteur d'une requête que la chaîne de sécurité laisse ANONYME parce qu'elle s'authentifie elle-même (ADR 0121 :
     * le serveur SCIM d'un locataire, authentifié par son jeton) : posé par le handler APRÈS sa vérification, il fait
     * écrire la ligne du journal au nom de cet acteur. Jamais lu d'un en-tête.
     */
    public record Actor(String tenantId, String principalType, String principalName, String actor) {
    }

    private volatile Denial denial;
    private volatile Actor actor;
    private volatile String externalRef;

    /** Le premier refus note, ou {@code null}. */
    public Denial denial() {
        return this.denial;
    }

    /** Note un refus ; seul le premier compte (c'est lui qui a arrete la requete). */
    public void deny(String permission, String resourceType, String resourceId) {
        if (this.denial == null) {
            this.denial = new Denial(permission, resourceType, resourceId);
        }
    }

    /** L'acteur vérifié par le handler, ou {@code null}. */
    public Actor actor() {
        return this.actor;
    }

    /** La référence externe notée par le handler (celle que l'appelant a posée au lancement d'un run), ou {@code null}. */
    public String externalRef() {
        return this.externalRef;
    }

    /**
     * Note, dans le journal de la requête en cours s'il y en a un, la référence externe que l'appelant a posée (lancement
     * d'un run) : elle est écrite dans la ligne d'audit. Ne lève rien et ne bloque rien : un {@code Mono} vide.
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
     * Note, dans le journal de la requête en cours s'il y en a un, l'acteur que le handler vient d'authentifier
     * lui-même. Ne lève rien et ne bloque rien : un {@code Mono} vide.
     */
    public static Mono<Void> markActor(Actor actor) {
        return Mono.deferContextual(context -> {
            context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> trail.actor = actor);
            return Mono.empty();
        });
    }

    /**
     * Note, dans le journal de la requete en cours s'il y en a un, un refus de POLITIQUE (et non de droit RBAC) : la
     * ligne est ecrite {@code DENIED}, l'action deduite du chemin. Ne leve rien et ne bloque rien : un {@code Mono} vide.
     */
    public static Mono<Void> markRefused() {
        return Mono.deferContextual(context -> {
            context.<AuditTrail>getOrEmpty(KEY).ifPresent(trail -> trail.deny(null, null, null));
            return Mono.empty();
        });
    }

    /**
     * Note, dans le journal de la requete en cours s'il y en a un, le refus des {@code scopes}.
     * Ne leve rien et ne bloque rien : un {@code Mono} vide.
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

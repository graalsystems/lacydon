package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import reactor.util.context.ContextView;

import java.time.Instant;
import java.util.UUID;

/**
 * Ce qu'une création idempotente échange entre le handler, le gestionnaire ({@code IdempotentCreationInputPort}) et le
 * code qui crée la ressource.
 */
public final class IdempotentCreation {

    /**
     * La clé du contexte Reactor qui porte l'identifiant PRÉ-ATTRIBUÉ de la ressource à créer. Le gestionnaire le pose
     * avant d'appeler le créateur ; {@code JobManager} le lit à la place d'un UUID tiré au hasard. Sans clé
     * d'idempotence, rien n'est posé et l'identifiant reste aléatoire, comme avant.
     */
    public static final String ID_KEY = IdempotentCreation.class.getName() + ".id";

    private IdempotentCreation() {
    }

    /** L'identifiant pré-attribué du contexte, sinon un UUID neuf. */
    public static String idFrom(ContextView context) {
        return context.<String>getOrEmpty(ID_KEY).orElseGet(() -> UUID.randomUUID().toString());
    }

    /** Une réservation de clé : ce que le stockage garde. */
    public record Claim(String tenantId, String principalId, String operation, String key, String fingerprint,
                        String resourceId, Instant created) {
    }

    /** Le résultat d'une demande de création idempotente. */
    public sealed interface Outcome<T> {
        /** La ressource vient d'être créée par cette requête. */
        record Created<T>(T value) implements Outcome<T> {
        }

        /** La clé était déjà réservée et sa ressource existe : la voici, rien n'a été créé. */
        record Replayed<T>(T value) implements Outcome<T> {
        }

        /** La première requête de cette clé s'exécute encore : réessayer. */
        record InProgress<T>(int retryAfterSeconds) implements Outcome<T> {
        }
    }
}

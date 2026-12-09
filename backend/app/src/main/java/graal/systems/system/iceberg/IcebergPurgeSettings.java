package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;
import java.util.Locale;

/**
 * La purge des tables du catalogue Iceberg FAITE PAR graal-api, et non par Polaris (ADR 0117, #446) :
 * {@code graal.iceberg.purge.*}.
 *
 * @param enabled         la boucle de purge tourne sur cette réplique (faux : les demandes restent en file)
 * @param interval        le pas de la boucle (une purge au plus par pas et par réplique)
 * @param batchSize       clés par {@code DeleteObjects} (1 à 1000, plafond de S3)
 * @param objectsPerSecond débit plafond des suppressions, par réplique
 * @param lease           le bail d'une purge en cours ; renouvelé à chaque lot
 * @param maxAttempts     au-delà, la demande passe {@code failed} (journal ERREUR, reprise à la main)
 * @param defaultPolicy   la règle d'un locataire sans métadonnée {@value IcebergTablePurges#POLICY_KEY}
 */
public record IcebergPurgeSettings(boolean enabled, Duration interval, int batchSize, int objectsPerSecond, Duration lease,
                                   int maxAttempts, Policy defaultPolicy) {

    /** Qui peut demander un {@code DROP TABLE … PURGE} dans un locataire. */
    public enum Policy {
        /** Toute identité qui a le droit de supprimer la table ({@code /catalog/delete}). */
        ALLOWED,
        /** Les seuls administrateurs du locataire ({@code /tenant/admin}) ; les autres reçoivent 403. */
        ADMINS;

        /** {@code allowed} ou {@code admins} ; toute autre valeur est refusée (pas de repli muet). */
        public static Policy parse(String value) {
            String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
            return switch (v) {
                case "", "allowed" -> ALLOWED;
                case "admins" -> ADMINS;
                default -> throw new IllegalArgumentException("règle de purge inconnue « " + value + " » : allowed ou admins (ADR 0117)");
            };
        }
    }

    public IcebergPurgeSettings {
        if (batchSize < 1 || batchSize > 1000) {
            throw new IllegalArgumentException("graal.iceberg.purge.batch-size : 1 à 1000 (DeleteObjects), reçu " + batchSize);
        }
        if (objectsPerSecond < 1) {
            throw new IllegalArgumentException("graal.iceberg.purge.objects-per-second : au moins 1, reçu " + objectsPerSecond);
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("graal.iceberg.purge.max-attempts : au moins 1, reçu " + maxAttempts);
        }
    }

    /** Les valeurs par défaut (celles d'{@code application.yml}). */
    public static IcebergPurgeSettings defaults() {
        return new IcebergPurgeSettings(true, Duration.ofSeconds(5), 500, 500, Duration.ofMinutes(10), 5, Policy.ALLOWED);
    }
}

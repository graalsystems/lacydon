package graal.systems.core.storage.sts;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Duration;

/**
 * Les réglages des identifiants temporaires des runs ({@code graal.storage.sts.*}, [ADR 0101]). Les bornes de
 * charge sont des plafonds DURS : rien ne les dépasse, une demande de trop échoue nommée.
 *
 * @param enabled           {@code graal.storage.sts.enabled} — faux par défaut : les runs reçoivent les clés
 *                          permanentes comme avant
 * @param allowUntrusted    {@code graal.storage.sts.allow-untrusted} — une infrastructure NON fiable reçoit-elle
 *                          des identifiants temporaires bornés (bibliothèques, staging hadoop) ? Faux par défaut
 * @param endpoint          l'endpoint du STS, qui est celui du stockage des buckets couverts
 * @param region            la région de signature
 * @param roleArn           le rôle unique de la plateforme (RGW) ; MinIO l'ignore
 * @param accessKey         l'identifiant de l'appelant (utilisateur {@code graal-sts}, en qui le rôle a confiance)
 * @param secretKey         son secret
 * @param maxConcurrent     appels STS simultanés au plus (toutes demandes confondues)
 * @param ratePerSecond     appels STS par seconde au plus
 * @param acquireTimeout    attente maximale d'une place ; au-delà, {@code THROTTLED} sans appel
 * @param maxDuration       durée maximale demandée (≤ {@code max_session_duration} du rôle)
 * @param reuseMargin       marge de validité exigée en plus de la durée du run pour réutiliser une entrée du cache
 * @param retries           reprises sur panne transitoire (jamais sur un refus)
 * @param backoff           attente avant la première reprise (doublée ensuite, avec gigue)
 * @param circuitFailures   échecs transitoires consécutifs qui ouvrent le disjoncteur
 * @param circuitOpen       durée d'ouverture du disjoncteur
 * @param cacheMaxEntries   entrées du cache au plus
 */
public record StsSettings(boolean enabled, boolean allowUntrusted, String endpoint, String region, String roleArn,
                          String accessKey, String secretKey, int maxConcurrent, double ratePerSecond,
                          Duration acquireTimeout, Duration maxDuration, Duration reuseMargin, int retries,
                          Duration backoff, int circuitFailures, Duration circuitOpen, int cacheMaxEntries) {

    /** Le minimum d'AWS et de RGW ({@code rgw_sts_min_session_duration}, 900 s par défaut). */
    public static final Duration MIN_DURATION = Duration.ofSeconds(900);

    public static StsSettings disabled() {
        return new StsSettings(false, false, null, "us-east-1", null, null, null, 4, 10, Duration.ofSeconds(5),
                Duration.ofHours(1), Duration.ofMinutes(5), 2, Duration.ofMillis(200), 5, Duration.ofSeconds(30), 1000);
    }

    public StsSettings {
        if (maxConcurrent < 1 || ratePerSecond <= 0 || retries < 0 || circuitFailures < 1 || cacheMaxEntries < 1) {
            throw new IllegalArgumentException("graal.storage.sts : plafonds invalides (max-concurrent ≥ 1, rate-per-second > 0, "
                    + "retries ≥ 0, circuit-failures ≥ 1, cache-max-entries ≥ 1)");
        }
        if (maxDuration == null || maxDuration.compareTo(MIN_DURATION) < 0) {
            throw new IllegalArgumentException("graal.storage.sts.max-duration doit valoir au moins 900 s (PT15M)");
        }
    }
}

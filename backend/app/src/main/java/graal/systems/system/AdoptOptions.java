package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Data;

/**
 * Ce qu'il faut à graal pour suivre un cluster Zalando existant en standby, par le rejeu de son archive WAL-G sur S3
 * (ADR 0119). Le cluster source n'est jamais lu ni écrit par graal-api. Aucun secret ici : {@code credentialsSecretId}
 * désigne un secret du locataire (JSON : {@code s3_access_key}, {@code s3_secret_key}, {@code postgres_password},
 * {@code standby_password}, {@code read_only_user}, {@code read_only_password}).
 */
@Data
public class AdoptOptions {
    private String credentialsSecretId;
    /** {@code s3://<bucket>/<préfixe>} de l'archive WAL-G de la source. */
    private String s3WalPath;
    /** Point d accès S3 (http ou https) ; vide pour AWS. */
    private String s3Endpoint;
    private String s3Region;
    /** Version majeure de PostgreSQL de la source (17). */
    private String sourceVersion;
    /**
     * Réglages de la source qu'un standby doit égaler ou dépasser (liste fermée {@code ZalandoAdoptedCluster.PARAMETERS},
     * entiers seulement). Sans eux, l'opérateur part de ses défauts (max_connections 100 contre 300 à la source), Patroni
     * pose « pending restart » et l'opérateur redémarre PostgreSQL à chaque synchro, toutes les 30 min (mesuré le 2026-11-29).
     */
    private java.util.Map<String, String> parameters;
}

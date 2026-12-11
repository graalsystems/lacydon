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
    /**
     * Namespaces du MÊME cluster Kubernetes dont TOUS les pods peuvent joindre le port 5432 du cluster adopté (au plus 5,
     * ADR 0119, précision du 2026-12-10). Modifiable après coup par PATCH : la NetworkPolicy est réécrite.
     */
    private java.util.List<String> clientNamespaces;
    /**
     * Secret du namespace du cluster qui porte SA PROPRE identité S3 de sauvegarde (format du rôle {@code postgres-walg-bucket}
     * de la plateforme : {@code WAL_S3_BUCKET}, {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY}), nommé
     * {@code <cluster>-walg-<env>}. Sans lui, un cluster promu n'archive rien : l'opérateur ne fournit pas de clés S3
     * (mesuré le 2026-12-11, 0 WAL archivé depuis la promotion). Modifiable par PATCH ; graal ne lit jamais ses valeurs.
     */
    private String backupSecret;

    /** Vrai si tout est identique, {@code clientNamespaces} et {@code backupSecret} mis à part (champs qu'un PATCH peut changer). */
    public boolean sameSourceAs(AdoptOptions other) {
        if (other == null) {
            return false;
        }
        AdoptOptions mine = new AdoptOptions();
        mine.setCredentialsSecretId(credentialsSecretId);
        mine.setS3WalPath(s3WalPath);
        mine.setS3Endpoint(s3Endpoint);
        mine.setS3Region(s3Region);
        mine.setSourceVersion(sourceVersion);
        mine.setParameters(parameters);
        AdoptOptions theirs = new AdoptOptions();
        theirs.setCredentialsSecretId(other.credentialsSecretId);
        theirs.setS3WalPath(other.s3WalPath);
        theirs.setS3Endpoint(other.s3Endpoint);
        theirs.setS3Region(other.s3Region);
        theirs.setSourceVersion(other.sourceVersion);
        theirs.setParameters(other.parameters);
        return mine.equals(theirs);
    }

    /** {@code clientNamespaces} sans {@code null} : liste vide si absent. */
    public java.util.List<String> clientNamespacesOrEmpty() {
        return clientNamespaces == null ? java.util.List.of() : clientNamespaces;
    }
}

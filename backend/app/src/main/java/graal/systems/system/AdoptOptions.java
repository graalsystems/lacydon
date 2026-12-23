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
 * What graal needs to follow an existing Zalando cluster as a standby, by replaying its WAL-G archive on S3
 * (ADR 0119). The source cluster is never read or written by graal-api. No secret here: {@code credentialsSecretId}
 * designates a tenant secret (JSON: {@code s3_access_key}, {@code s3_secret_key}, {@code postgres_password},
 * {@code standby_password}, {@code read_only_user}, {@code read_only_password}).
 */
@Data
public class AdoptOptions {
    private String credentialsSecretId;
    /** {@code s3://<bucket>/<prefix>} of the source's WAL-G archive. */
    private String s3WalPath;
    /** S3 endpoint (http or https); empty for AWS. */
    private String s3Endpoint;
    private String s3Region;
    /** PostgreSQL major version of the source (17). */
    private String sourceVersion;
    /**
     * Source settings that a standby must equal or exceed (closed list {@code ZalandoAdoptedCluster.PARAMETERS},
     * integers only). Without them, the operator starts from its defaults (max_connections 100 against 300 at the
     * source), Patroni sets "pending restart" and the operator restarts PostgreSQL on every sync, every 30 min
     * (measured on 2026-11-29).
     */
    private java.util.Map<String, String> parameters;
    /**
     * Namespaces of the SAME Kubernetes cluster whose pods can ALL reach port 5432 of the adopted cluster (at most 5,
     * ADR 0119, clarification of 2026-12-10). Modifiable afterwards by PATCH: the NetworkPolicy is rewritten.
     */
    private java.util.List<String> clientNamespaces;
    /**
     * Secret of the cluster namespace that carries ITS OWN backup S3 identity (format of the platform's
     * {@code postgres-walg-bucket} role: {@code WAL_S3_BUCKET}, {@code AWS_ACCESS_KEY_ID}, {@code
     * AWS_SECRET_ACCESS_KEY}),
     * named {@code <cluster>-walg-<env>}. Without it, a promoted cluster archives nothing: the operator provides
     * no S3 keys
     * (measured on 2026-12-11, 0 WAL archived since the promotion). Modifiable by PATCH; graal never reads its
     * values.
     */
    private String backupSecret;

    /** True if everything is identical, {@code clientNamespaces} and {@code backupSecret} aside (fields a PATCH can change). */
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

    /** {@code clientNamespaces} without {@code null}: empty list if absent. */
    public java.util.List<String> clientNamespacesOrEmpty() {
        return clientNamespaces == null ? java.util.List.of() : clientNamespaces;
    }
}

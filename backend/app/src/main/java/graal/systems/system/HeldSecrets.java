package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Secret;

import java.util.Map;
import java.util.Set;

/**
 * The secrets that the platform HOLDS: written into the tenant vault by graal-api, never returned to anyone.
 * The root key of a managed KDC (ADR 0114, lot KG1): whoever reads it forges any ticket of the realm; and the
 * password of the migration account of a managed database ({@link #DATAWAREHOUSE_MIGRATION_LABEL}, 2026-11-12).
 * {@code /secret/read} therefore does not open it — neither through {@code /secrets}, nor by citing it in a
 * job's secrets,
 * an image's credentials or a connection — and {@code /secret/edit} or {@code /secret/delete} neither replace
 * nor remove it: only the KDC manager does ({@code internalOpenHeldSecret}, {@code internalDeleteHeldSecret}).
 * Recognized by its label, set at creation and immutable ({@code SecretManager#IMMUTABLE_LABELS}).
 */
public final class HeldSecrets {

    /** The label of the root key of a managed KDC: its value is the KDC id. */
    public static final String KDC_ROOT_LABEL = "kerberos_kdc";

    /**
     * The label of the password of the MIGRATION account of a managed database ({@code graal_migrate}, which
     * writes; ADR 0100,
     * addendum of 2026-11-12): its value is the warehouse id. It only goes into the Secret of a
     * {@code database-migration} run whose IDENTITY has {@code /datawarehouse/edit} on the warehouse: {@code
     * /secret/read} on
     * the tenant must not be enough to write into the database.
     */
    public static final String DATAWAREHOUSE_MIGRATION_LABEL = "datawarehouse_migration";

    /**
     * The label of the WRITE account (or key) of a managed store (ADR 0120): its value is the store id. It is only
     * handed to identities that have {@code /datastore/edit} on the store. For a SINGLE-account engine (Neo4j
     * Community), it carries this account — the superuser — and no read secret exists (review of 2026-11-14).
     */
    public static final String DATASTORE_WRITE_LABEL = "datastore_write";

    /**
     * The label of the READ-ONLY account (or key) of a managed store (security review of 2026-11-14): its value
     * is the store id. Sealed as ordinary before, it could be obtained with {@code /secret/read} alone (by citing
     * it in a
     * job's secrets), without {@code /datastore/read}: a Tenant Developer, who has no {@code /datastore/*}
     * permission,
     * could read it. It is only handed to identities that have {@code /datastore/read} on the store
     * ({@code DataStoreManager#internalRunAccount}); graal-api alone opens it for inspection. The managed connection
     * carries no copy of it.
     */
    public static final String DATASTORE_READ_LABEL = "datastore_read";

    /**
     * The label of the ADMINISTRATION account of a managed store (ADR 0120, lots 6 to 8: OpenSearch's {@code admin},
     * Enterprise's {@code neo4j}, Milvus's {@code root}): its value is the store id. Handed to NOBODY: graal-api
     * alone opens it, for the draining of a scale-down (lot 9).
     */
    public static final String DATASTORE_ADMIN_LABEL = "datastore_admin";

    public static final Set<String> LABELS = Set.of(KDC_ROOT_LABEL, DATAWAREHOUSE_MIGRATION_LABEL, DATASTORE_WRITE_LABEL,
            DATASTORE_READ_LABEL, DATASTORE_ADMIN_LABEL);

    private HeldSecrets() {
    }

    public static boolean isHeld(Secret secret) {
        return secret != null && isHeld(secret.getLabels());
    }

    public static boolean isHeld(Map<String, String> labels) {
        return labels != null && LABELS.stream().anyMatch(labels::containsKey);
    }

    /** For the error message: what the secret protects, never its value. */
    public static String holder(Secret secret) {
        if (secret.getLabels() != null && secret.getLabels().containsKey(KDC_ROOT_LABEL)) {
            return "root key of the managed Kerberos KDC " + secret.getLabels().get(KDC_ROOT_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATAWAREHOUSE_MIGRATION_LABEL)) {
            return "migration account of the managed data warehouse " + secret.getLabels().get(DATAWAREHOUSE_MIGRATION_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_WRITE_LABEL)) {
            return "write account of the managed data store " + secret.getLabels().get(DATASTORE_WRITE_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_READ_LABEL)) {
            return "read-only account of the managed data store " + secret.getLabels().get(DATASTORE_READ_LABEL);
        }
        if (secret.getLabels() != null && secret.getLabels().containsKey(DATASTORE_ADMIN_LABEL)) {
            return "administration account of the managed data store " + secret.getLabels().get(DATASTORE_ADMIN_LABEL);
        }
        return "platform";
    }
}

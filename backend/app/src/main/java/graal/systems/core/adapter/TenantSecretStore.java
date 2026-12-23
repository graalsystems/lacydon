package graal.systems.core.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;

/**
 * The vault of a tenant's secrets (ADR 0015).
 *
 * <p>A tenant secret (S3 credentials of the buckets, secret of the {@code proxy} client, secret
 * of the "graal Application") lives <strong>in the tenant's metadata</strong>, in a sealed
 * form that this port can open. The registry opens on read, reseals on write;
 * the domain only sees clear text; the API sees neither.</p>
 *
 * <p>One implementation: {@code EncryptedMetadataTenantSecretStore} (AES-256-GCM, key derived from
 * {@code GRAAL_SECRETS_SALT_KEY} by HKDF with the tenant id as context, the sealed
 * value IS the metadata), behind {@code RoutingTenantSecretStore}. The inherited {@code VaultTenantSecretStore}
 * (Vault designated by the {@code vault-endpoint} metadata) was removed on 2026-10-27: a tenant's EXTERNAL
 * vault (ADR 0095) only takes the values of its {@code /secrets} secrets
 * ({@code TenantSecretValues}, system context); what this port seals stays in the database.</p>
 *
 * <p>Why a port and not Infisical: {@code graal-api} has no write permission in the
 * platform vault, and giving it one for v1 is a decision that has not been taken
 * (docs/handoff/J2.md §4bis).</p>
 */
public interface TenantSecretStore {

    /**
     * Seals {@code plaintext} for the tenant's key {@code key}, and returns <strong>what has to be
     * written in the metadata</strong> in place of the clear text.
     */
    String seal(Tenant tenant, String key, String plaintext);

    /**
     * Returns the clear text of a value read from the metadata. A value that this store does not
     * recognize as sealed is returned as is: it is ordinary metadata.
     */
    String open(Tenant tenant, String key, String stored);

    /** True if {@code stored} carries the mark of this store. */
    boolean isSealed(String stored);

    /**
     * Root rotation (ADR 0039, 2026-10-10): true if {@code stored} is sealed by this store
     * under a root or a format that is no longer the current one. Default: never (external store).
     */
    default boolean needsResealing(String stored) {
        return false;
    }

    /** The value resealed under the current root (re-wrapping), or as is if there is nothing to do. */
    default String reseal(Tenant tenant, String key, String stored) {
        return stored;
    }

    /** The root id of a sealed value ({@code v1} for the old format), {@code null} otherwise. */
    default String keyIdOf(String stored) {
        return null;
    }

    /** Forgets the secret in an external store. No effect when the sealed value lives in the database. */
    default void forget(Tenant tenant, String key) {
    }

    /**
     * Seals {@code plaintext} and stores it in the tenant's metadata, marking the key
     * as secret ({@link Metadata#markSecret}): this marking is what the API reads in order not to
     * return it.
     */
    default void sealInto(Tenant tenant, String key, String plaintext) {
        if (tenant.getMetadata() == null) {
            tenant.setMetadata(new Metadata());
        }
        tenant.getMetadata().set(key, seal(tenant, key, plaintext));
        tenant.getMetadata().markSecret(key);
    }
}

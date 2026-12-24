package graal.systems.vault;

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

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;

/**
 * The {@link TenantSecretStore} that the application injects: the vault encrypted IN THE DATABASE (ADR 0015),
 * alone.
 *
 * <p>Until 2026-10-27, it also routed to a HashiCorp Vault designated by the tenant metadata
 * ({@code vault-endpoint}, {@code vault-token}) — the inheritance from the legacy code, through a library
 * that did not verify the certificate, and which answered {@code 501 tenant-secret-store} without Vault.
 * ADR 0095 removes it: a tenant's external vault is designated by {@code PUT /secret-store} and only carries the
 * values of its secrets ({@code /secrets}); everything that this port seals (metadata, identities,
 * kubeconfigs, LLM keys, external vault credentials…) stays in the database.</p>
 *
 * <p>A legacy sentinel ({@value #SENTINEL_TENANT}, {@value #SENTINEL_PLATFORM}) is still RECOGNIZED, so that
 * it never passes for a clear value: opening it answers {@code 501 feature_disabled / legacy-vault-sentinel}
 * (none on the target platform, where Vault never ran; the value must be entered again).</p>
 */
public final class RoutingTenantSecretStore implements TenantSecretStore {

    /** Legacy sentinel: the value was in Vault under {@code graal/clients/tenant/<id>/<key>}. */
    public static final String SENTINEL_TENANT = "secret:tenant";
    /** Legacy sentinel: the value was in Vault under {@code graal/platform/<key>}. */
    public static final String SENTINEL_PLATFORM = "secret:platform";

    private final EncryptedMetadataTenantSecretStore encrypted;

    public RoutingTenantSecretStore(EncryptedMetadataTenantSecretStore encrypted) {
        this.encrypted = encrypted;
    }

    private static boolean isLegacySentinel(String stored) {
        return SENTINEL_TENANT.equals(stored) || SENTINEL_PLATFORM.equals(stored);
    }

    @Override
    public String seal(Tenant tenant, String key, String plaintext) {
        return this.encrypted.seal(tenant, key, plaintext);
    }

    @Override
    public String open(Tenant tenant, String key, String stored) {
        if (this.encrypted.isSealed(stored)) {
            return this.encrypted.open(tenant, key, stored);
        }
        if (isLegacySentinel(stored)) {
            throw new FeatureDisabledException("legacy-vault-sentinel");
        }
        return stored;
    }

    @Override
    public boolean isSealed(String stored) {
        return this.encrypted.isSealed(stored) || isLegacySentinel(stored);
    }

    @Override
    public boolean needsResealing(String stored) {
        return this.encrypted.needsResealing(stored);
    }

    @Override
    public String reseal(Tenant tenant, String key, String stored) {
        return this.encrypted.isSealed(stored) ? this.encrypted.reseal(tenant, key, stored) : stored;
    }

    @Override
    public String keyIdOf(String stored) {
        return this.encrypted.keyIdOf(stored);
    }

    /** The current root of the in-database encryption (rotation state). */
    public String currentKeyId() {
        return this.encrypted.currentKeyId();
    }
}

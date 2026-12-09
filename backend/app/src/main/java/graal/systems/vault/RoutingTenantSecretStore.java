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
 * Le {@link TenantSecretStore} que l'application injecte : le coffre chiffré EN BASE (ADR 0015), seul.
 *
 * <p>Jusqu'au 2026-10-27, il aiguillait aussi vers un HashiCorp Vault désigné par les métadonnées du locataire
 * ({@code vault-endpoint}, {@code vault-token}) — l'héritage du legacy, par une bibliothèque qui ne vérifiait pas le
 * certificat, et qui répondait {@code 501 tenant-secret-store} sans Vault. L'ADR 0095 le retire : le coffre externe
 * d'un locataire se désigne par {@code PUT /secret-store} et ne porte que les valeurs de ses secrets
 * ({@code /secrets}) ; tout ce que ce port scelle (métadonnées, identités, kubeconfigs, clés LLM, identifiants du coffre
 * externe…) reste en base.</p>
 *
 * <p>Une sentinelle du legacy ({@value #SENTINEL_TENANT}, {@value #SENTINEL_PLATFORM}) reste RECONNUE, pour ne jamais
 * passer pour une valeur claire : l'ouvrir répond {@code 501 feature_disabled / legacy-vault-sentinel} (aucune sur la
 * plateforme cible, où Vault n'a jamais tourné ; la valeur est à ressaisir).</p>
 */
public final class RoutingTenantSecretStore implements TenantSecretStore {

    /** Sentinelle du legacy : la valeur était dans Vault sous {@code graal/clients/tenant/<id>/<clé>}. */
    public static final String SENTINEL_TENANT = "secret:tenant";
    /** Sentinelle du legacy : la valeur était dans Vault sous {@code graal/platform/<clé>}. */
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

    /** La racine courante du chiffrement en base (état de la rotation). */
    public String currentKeyId() {
        return this.encrypted.currentKeyId();
    }
}

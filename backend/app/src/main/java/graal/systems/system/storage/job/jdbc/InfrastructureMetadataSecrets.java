package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.SecretMetadataKeys;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.util.Map;
import java.util.function.BinaryOperator;

/**
 * Les secrets des MÉTADONNÉES d'une infrastructure, scellés en base (ADR 0015, 2026-10-30).
 *
 * <p>Avant : {@code custom-blob-storage-access-secret} — le secret d'ADMINISTRATION du stockage objet sur
 * lequel graal crée les buckets gérés (MinIO, Ceph) — vivait en clair dans {@code s_system.infrastructure.metadata},
 * alors que les métadonnées d'un locataire scellent depuis le 2026-10-03 toute clé nommée comme un secret
 * ({@link SecretMetadataKeys}). Même règle ici :</p>
 * <ul>
 *   <li>{@link #forStorage} — à l'ÉCRITURE (création et PATCH) : une copie où chaque clé nommée comme un secret,
 *       ou marquée secrète, est scellée si elle ne l'est pas déjà. L'objet du domaine reste en clair, marqué.</li>
 *   <li>{@link #open} — à la LECTURE : chaque valeur scellée est ouverte et sa clé marquée ; une valeur en clair
 *       d'une clé nommée comme un secret (ligne d'avant) est marquée aussi. Le domaine — et donc
 *       {@code MinioManagedBucketInfrastructureAdapter} par {@code ManagedBucketStorage.require} — reçoit du
 *       clair ; l'API caviarde ce qui est marqué ({@code InfrastructureResponses}).</li>
 * </ul>
 *
 * <p>Clé du scellement (donnée associée d'AES-GCM) : {@code infrastructure:<id>:metadata:<clé>} — une valeur
 * recopiée sur une autre ligne ou une autre clé ne s'ouvre pas. Locataire du scellement : celui de la ligne, et
 * pour une infrastructure GLOBALE (sans locataire, celle de la plateforme qui porte les buckets gérés)
 * {@value SharedConstants#ADMIN_TENANT}. Sans coffre (module coupé), la valeur reste en clair, et on le dit.</p>
 */
@Slf4j
public final class InfrastructureMetadataSecrets {

    private InfrastructureMetadataSecrets() {
    }

    public static String key(String infrastructureId, String metadataKey) {
        return "infrastructure:" + infrastructureId + ":metadata:" + metadataKey;
    }

    /**
     * La clé de scellement d'une métadonnée de {@code s_system.infrastructure_tenant_configuration} (2026-10-31) : la
     * configuration d'UN locataire sur une infrastructure. Préfixe distinct de {@link #key} : une valeur recopiée d'une
     * table à l'autre ne s'ouvre pas. Scellée sous le locataire de la ligne (colonne non nulle).
     */
    public static String tenantConfigurationKey(String configurationId, String metadataKey) {
        return "infrastructure-tenant-configuration:" + configurationId + ":metadata:" + metadataKey;
    }

    /** Le locataire sous lequel on scelle : celui de la ligne, la plateforme pour une infrastructure globale. */
    public static Tenant sealingTenant(String rowTenantId) {
        Tenant tenant = new Tenant();
        tenant.setId(StringUtils.isBlank(rowTenantId) ? SharedConstants.ADMIN_TENANT : rowTenantId);
        return tenant;
    }

    static Metadata open(TenantSecretStore store, String rowTenantId, String infrastructureId, Metadata stored) {
        return open(store, rowTenantId, infrastructureId, stored, InfrastructureMetadataSecrets::key);
    }

    /** {@link #open} pour une table dont la clé de scellement est {@code keyOf(id de la ligne, clé)}. */
    static Metadata open(TenantSecretStore store, String rowTenantId, String infrastructureId, Metadata stored,
                         BinaryOperator<String> keyOf) {
        if (stored == null) {
            return null;
        }
        Metadata opened = new Metadata();
        for (Map.Entry<String, Object> entry : stored.any().entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (store != null && value instanceof String s && store.isSealed(s)) {
                opened.set(key, store.open(sealingTenant(rowTenantId), keyOf.apply(infrastructureId, key), s));
                opened.markSecret(key);
            } else {
                opened.set(key, value);
                if (value != null && SecretMetadataKeys.isSecretByName(key)) {
                    // ligne d'avant le scellement : caviardée dès maintenant, scellée à la prochaine écriture
                    // (ou au démarrage, InfrastructureMetadataSealing)
                    opened.markSecret(key);
                }
            }
        }
        return opened;
    }

    /**
     * La copie à écrire en base. {@code current} n'est modifié que par son marquage : ce qui est rendu après
     * l'écriture est caviardé comme ce qui est lu.
     */
    static Metadata forStorage(TenantSecretStore store, String ownerTenantId, String infrastructureId, Metadata current) {
        return forStorage(store, ownerTenantId, infrastructureId, current, InfrastructureMetadataSecrets::key);
    }

    /** {@link #forStorage} pour une table dont la clé de scellement est {@code keyOf(id de la ligne, clé)}. */
    static Metadata forStorage(TenantSecretStore store, String ownerTenantId, String infrastructureId, Metadata current,
                               BinaryOperator<String> keyOf) {
        if (current == null) {
            return null;
        }
        Metadata copy = new Metadata();
        for (Map.Entry<String, Object> entry : current.any().entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            boolean secret = current.isSecret(key) || SecretMetadataKeys.isSecretByName(key);
            if (value == null || !secret || value.toString().isBlank()) {
                copy.set(key, value);
                continue;
            }
            String text = value.toString();
            current.markSecret(key);
            copy.markSecret(key);
            if (store == null || StringUtils.isBlank(infrastructureId)) {
                log.warn("métadonnée {} de l'infrastructure {} écrite EN CLAIR : {}", key, infrastructureId,
                        store == null ? "aucun coffre de locataire" : "pas d'identifiant");
                copy.set(key, text);
            } else {
                copy.set(key, store.isSealed(text) ? text : store.seal(sealingTenant(ownerTenantId), keyOf.apply(infrastructureId, key), text));
            }
        }
        return copy;
    }
}

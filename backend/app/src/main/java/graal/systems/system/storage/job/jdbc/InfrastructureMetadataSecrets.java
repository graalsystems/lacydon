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
 * The secrets of an infrastructure's METADATA, sealed in the database (ADR 0015, 2026-10-30).
 *
 * <p>Before: {@code custom-blob-storage-access-secret} — the ADMINISTRATION secret of the object storage on
 * which graal creates managed buckets (MinIO, Ceph) — lived in plaintext in {@code
 * s_system.infrastructure.metadata}, while a tenant's metadata has sealed since 2026-10-03 every key named like
 * a secret ({@link SecretMetadataKeys}). Same rule here:</p>
 * <ul>
 *   <li>{@link #forStorage} — on WRITE (creation and PATCH): a copy where each key named like a secret,
 *       or marked secret, is sealed if it is not already. The domain object stays in plaintext, marked.</li>
 *   <li>{@link #open} — on READ: each sealed value is opened and its key marked; a plaintext value
 *       of a key named like a secret (an earlier row) is marked too. The domain — and so
 *       {@code MinioManagedBucketInfrastructureAdapter} through {@code ManagedBucketStorage.require} — receives
 *       plaintext; the API redacts what is marked ({@code InfrastructureResponses}).</li>
 * </ul>
 *
 * <p>Sealing key (AES-GCM associated data): {@code infrastructure:<id>:metadata:<key>} — a value
 * copied onto another row or another key does not open. Sealing tenant: that of the row, and
 * for a GLOBAL infrastructure (without a tenant, the platform's one that carries managed buckets)
 * {@value SharedConstants#ADMIN_TENANT}. Without a vault (module turned off), the value stays in plaintext, and
 * we say so.</p>
 */
@Slf4j
public final class InfrastructureMetadataSecrets {

    private InfrastructureMetadataSecrets() {
    }

    public static String key(String infrastructureId, String metadataKey) {
        return "infrastructure:" + infrastructureId + ":metadata:" + metadataKey;
    }

    /**
     * The sealing key of a metadata entry of {@code s_system.infrastructure_tenant_configuration} (2026-10-31): the
     * configuration of ONE tenant on an infrastructure. Prefix distinct from {@link #key}: a value copied from one
     * table to the other does not open. Sealed under the row's tenant (non-null column).
     */
    public static String tenantConfigurationKey(String configurationId, String metadataKey) {
        return "infrastructure-tenant-configuration:" + configurationId + ":metadata:" + metadataKey;
    }

    /** The tenant under which we seal: that of the row, the platform for a global infrastructure. */
    public static Tenant sealingTenant(String rowTenantId) {
        Tenant tenant = new Tenant();
        tenant.setId(StringUtils.isBlank(rowTenantId) ? SharedConstants.ADMIN_TENANT : rowTenantId);
        return tenant;
    }

    static Metadata open(TenantSecretStore store, String rowTenantId, String infrastructureId, Metadata stored) {
        return open(store, rowTenantId, infrastructureId, stored, InfrastructureMetadataSecrets::key);
    }

    /** {@link #open} for a table whose sealing key is {@code keyOf(row id, key)}. */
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
                    // row from before sealing: redacted from now on, sealed at the next write
                    // (or at startup, InfrastructureMetadataSealing)
                    opened.markSecret(key);
                }
            }
        }
        return opened;
    }

    /**
     * The copy to write to the database. {@code current} is only modified by its marking: what is returned after
     * the write is redacted like what is read.
     */
    static Metadata forStorage(TenantSecretStore store, String ownerTenantId, String infrastructureId, Metadata current) {
        return forStorage(store, ownerTenantId, infrastructureId, current, InfrastructureMetadataSecrets::key);
    }

    /** {@link #forStorage} for a table whose sealing key is {@code keyOf(row id, key)}. */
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
                log.warn("metadata {} of infrastructure {} written IN CLEAR TEXT: {}", key, infrastructureId,
                        store == null ? "no tenant vault" : "no identifier");
                copy.set(key, text);
            } else {
                copy.set(key, store.isSealed(text) ? text : store.seal(sealingTenant(ownerTenantId), keyOf.apply(infrastructureId, key), text));
            }
        }
        return copy;
    }
}

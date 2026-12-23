package graal.systems.tenant.api;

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

import java.util.Map;

/**
 * What the API returns of a tenant (ADR 0015): everything, except its secrets.
 *
 * <p>The registry opens the secrets on read so that the domain (scheduler, storage) receives
 * usable credentials; the object arriving here therefore carries PLAINTEXT, marked as such
 * ({@link Metadata#isSecret}). {@code Views.Internal} filters nothing in a {@code Metadata} —
 * it is a free map, without a per-key view — and returned everything. Measured on the image on 2026-09-25,
 * before this filter: {@code GET /tenants/{id}} with a {@code platform-admin} token showed
 * {@code libraries-blob-storage-access-secret} in plaintext.</p>
 *
 * <p>The value is replaced with {@value #MASK}, as {@code UserManager} does for the password:
 * the reader knows that a value exists, never which one. The domain object is not touched (it is
 * cached in {@code TenantManager}): what goes out is a copy.</p>
 */
final class TenantResponses {

    static final String MASK = "***";

    private TenantResponses() {
    }

    static Tenant redacted(Tenant tenant) {
        if (tenant == null || tenant.getMetadata() == null || tenant.getMetadata().secretKeys().isEmpty()) {
            return tenant;
        }
        Tenant copy = new Tenant();
        copy.setId(tenant.getId());
        copy.setName(tenant.getName());
        copy.setType(tenant.getType());
        copy.setRealm(tenant.getRealm());
        copy.setEmail(tenant.getEmail());
        copy.setDescription(tenant.getDescription());
        copy.setSku(tenant.getSku());
        copy.setCreated(tenant.getCreated());
        copy.setUpdated(tenant.getUpdated());
        Metadata metadata = new Metadata();
        for (Map.Entry<String, Object> entry : tenant.getMetadata().any().entrySet()) {
            metadata.set(entry.getKey(), tenant.getMetadata().isSecret(entry.getKey()) ? MASK : entry.getValue());
        }
        copy.setMetadata(metadata);
        return copy;
    }
}

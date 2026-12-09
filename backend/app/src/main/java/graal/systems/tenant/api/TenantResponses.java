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
 * Ce que l'API rend d'un locataire (ADR 0015) : tout, sauf ses secrets.
 *
 * <p>Le registre ouvre les secrets a la lecture pour que le domaine (scheduler, stockage) recoive
 * des identifiants utilisables ; l'objet qui arrive ici porte donc du CLAIR, marque comme tel
 * ({@link Metadata#isSecret}). {@code Views.Internal} ne filtre rien dans une {@code Metadata} —
 * c'est une carte libre, sans vue par cle — et rendait tout. Mesure sur l'image le 2026-09-25,
 * avant ce filtre : {@code GET /tenants/{id}} avec un jeton {@code platform-admin} montrait
 * {@code libraries-blob-storage-access-secret} en clair.</p>
 *
 * <p>La valeur est remplacee par {@value #MASK}, comme {@code UserManager} le fait du mot de passe :
 * le lecteur sait qu'une valeur existe, jamais laquelle. L'objet du domaine n'est pas touche (il est
 * en cache dans {@code TenantManager}) : c'est une copie qui sort.</p>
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

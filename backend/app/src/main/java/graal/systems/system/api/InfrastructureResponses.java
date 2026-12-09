package graal.systems.system.api;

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
import graal.systems.system.Infrastructure;
import org.springframework.beans.BeanUtils;

import java.util.List;
import java.util.Map;

/**
 * Ce que l'API rend d'une infrastructure : tout, sauf les valeurs secrètes de ses métadonnées (2026-10-30,
 * ADR 0015). Le registre les ouvre à la lecture pour que le domaine (buckets gérés) reçoive des identifiants
 * utilisables ; l'objet porte donc du CLAIR, marqué ({@link Metadata#isSecret}). La vue {@code Internal} de
 * l'administrateur de la plateforme ne filtre rien dans une {@code Metadata} (carte libre) : avant ce filtre,
 * {@code GET /infrastructures/default} rendait {@code custom-blob-storage-access-secret} en clair. Même masque
 * que les métadonnées d'un locataire ({@value SecretMetadataKeys#MASK}). L'objet du domaine n'est pas touché :
 * c'est une copie qui sort.
 */
final class InfrastructureResponses {

    private InfrastructureResponses() {
    }

    static Infrastructure redacted(Infrastructure infrastructure) {
        if (infrastructure == null || infrastructure.getMetadata() == null) {
            return infrastructure;
        }
        Metadata source = infrastructure.getMetadata();
        boolean any = source.any().keySet().stream().anyMatch(k -> source.isSecret(k) || SecretMetadataKeys.isSecretByName(k));
        if (!any) {
            return infrastructure;
        }
        Infrastructure copy = new Infrastructure();
        BeanUtils.copyProperties(infrastructure, copy);
        Metadata metadata = new Metadata();
        for (Map.Entry<String, Object> entry : source.any().entrySet()) {
            boolean secret = source.isSecret(entry.getKey()) || SecretMetadataKeys.isSecretByName(entry.getKey());
            metadata.set(entry.getKey(), secret && entry.getValue() != null ? SecretMetadataKeys.MASK : entry.getValue());
        }
        copy.setMetadata(metadata);
        return copy;
    }

    static List<Infrastructure> redacted(List<Infrastructure> infrastructures) {
        return infrastructures.stream().map(InfrastructureResponses::redacted).toList();
    }

    /**
     * Un PATCH qui renvoie le masque (un client qui remplace {@code /metadata} entier par ce qu'il a lu) GARDE
     * la valeur d'avant, au lieu de sceller {@value SecretMetadataKeys#MASK} à la place du vrai secret.
     */
    static Infrastructure keepMaskedSecrets(Infrastructure before, Infrastructure patched) {
        if (before == null || patched == null || before.getMetadata() == null || patched.getMetadata() == null) {
            return patched;
        }
        for (Map.Entry<String, Object> entry : patched.getMetadata().any().entrySet()) {
            if (SecretMetadataKeys.MASK.equals(entry.getValue()) && before.getMetadata().any().get(entry.getKey()) != null) {
                entry.setValue(before.getMetadata().any().get(entry.getKey()));
            }
        }
        return patched;
    }
}

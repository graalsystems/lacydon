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
 * What the API returns of an infrastructure: everything, except the secret values of its metadata
 * (2026-10-30, ADR 0015). The registry opens them on read so that the domain (managed buckets) receives
 * usable credentials; the object therefore carries CLEAR TEXT, marked ({@link Metadata#isSecret}). The
 * platform administrator's {@code Internal} view filters nothing in a {@code Metadata} (free-form map):
 * before this filter, {@code GET /infrastructures/default} returned
 * {@code custom-blob-storage-access-secret} in clear text. Same mask as the metadata of a tenant
 * ({@value SecretMetadataKeys#MASK}). The domain object is not touched: it is a copy that goes out.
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
     * A PATCH that sends the mask back (a client replacing the whole {@code /metadata} with what it read) KEEPS
     * the previous value, instead of sealing {@value SecretMetadataKeys#MASK} in place of the real secret.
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

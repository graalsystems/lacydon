package graal.systems.tenant.jdbc;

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
import graal.systems.core.adapter.TenantSecretStore;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the registry does with secrets at the database boundary (ADR 0015), isolated from R2DBC so it
 * can be proven without a database.
 *
 * <ul>
 *   <li>{@link #open} — on READ: each sealed value is opened and its key marked
 *       secret; the domain gets clear text, the API will know what not to return.</li>
 *   <li>{@link #forStorage} — on WRITE: a copy where each secret key is sealed if it
 *       is not already. "Secret" = marked on the object, sealed in the current row, OR
 *       named like a secret ({@link #SECRET_SUFFIXES}):
 *       the marking does not survive the JSON round trip of a {@code PATCH}, the database does. Without
 *       this second criterion, a {@code PATCH /tenants/{id}} rewrote IN CLEAR TEXT what the read had
 *       opened — this was already true of the legacy code with Vault.</li>
 * </ul>
 */
final class TenantMetadataSecrets {

    private final TenantSecretStore store;

    TenantMetadataSecrets(TenantSecretStore store) {
        this.store = store;
    }

    /** Opened metadata: sealed values decrypted and marked, null values discarded. */
    Metadata open(Tenant tenant, Metadata stored) {
        Metadata opened = new Metadata();
        if (stored == null) {
            return opened;
        }
        for (Map.Entry<String, Object> entry : stored.any().entrySet()) {
            Object value = entry.getValue();
            if (value == null) {
                continue;
            }
            if (value instanceof String s && this.store.isSealed(s)) {
                opened.set(entry.getKey(), this.store.open(tenant, entry.getKey(), s));
                opened.markSecret(entry.getKey());
            } else {
                opened.set(entry.getKey(), value);
                if (isSecretByName(entry.getKey())) {
                    // a row from before sealing by name: redacted from now on, sealed
                    // at the next write
                    opened.markSecret(entry.getKey());
                }
            }
        }
        return opened;
    }

    /**
     * Suffixes of a metadata key that is SECRET by its name (2026-10-03). Before, only a key already
     * sealed or marked was secret: a NEW key ({@code registry-password},
     * {@code notification-mail-password}, {@code vault-token}… added by {@code PATCH} or at
     * creation) went IN CLEAR TEXT into the database.
     */
    static final List<String> SECRET_SUFFIXES = graal.systems.core.SecretMetadataKeys.SECRET_SUFFIXES;

    /** The rule is shared with the metadata of an infrastructure (2026-10-30): {@link graal.systems.core.SecretMetadataKeys}. */
    static boolean isSecretByName(String key) {
        return graal.systems.core.SecretMetadataKeys.isSecretByName(key);
    }

    /** The keys whose value is sealed, as the database holds them. */
    Set<String> sealedKeys(Metadata stored) {
        Set<String> keys = new LinkedHashSet<>();
        if (stored == null) {
            return keys;
        }
        for (Map.Entry<String, Object> entry : stored.any().entrySet()) {
            if (entry.getValue() instanceof String s && this.store.isSealed(s)) {
                keys.add(entry.getKey());
            }
        }
        return keys;
    }

    /**
     * The copy to write to the database. The tenant object is not modified, except for its marking: the
     * resealed keys are marked secret on it, so that what is returned after the write is
     * redacted like what is read.
     */
    Metadata forStorage(Tenant tenant, Set<String> previouslySealed) {
        Metadata copy = new Metadata();
        Metadata current = tenant.getMetadata();
        if (current == null) {
            return copy;
        }
        Set<String> secret = new LinkedHashSet<>(previouslySealed);
        secret.addAll(current.secretKeys());
        for (Map.Entry<String, Object> entry : current.any().entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value != null && (secret.contains(key) || isSecretByName(key))) {
                String text = value.toString();
                copy.set(key, this.store.isSealed(text) ? text : this.store.seal(tenant, key, text));
                copy.markSecret(key);
                current.markSecret(key);
            } else {
                copy.set(key, value);
            }
        }
        return copy;
    }
}

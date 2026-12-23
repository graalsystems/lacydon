package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;
import java.util.Locale;

/**
 * A metadata key is SECRET by its name (ADR 0015): sealed on write, even a NEW one, and
 * redacted on read. Rule written on 2026-10-03 for a tenant's metadata
 * ({@code TenantMetadataSecrets}), extended on 2026-10-30 to that of an infrastructure
 * ({@code custom-blob-storage-access-secret}, the S3 administration secret of managed buckets, was in
 * clear text). A single rule for both, here.
 */
public final class SecretMetadataKeys {

    public static final List<String> SECRET_SUFFIXES = List.of("-access-id", "-access-secret", "-secret", "-password", "-token");

    /** What an API response shows in place of a secret value: that it exists, never which one. */
    public static final String MASK = "***";

    private SecretMetadataKeys() {
    }

    public static boolean isSecretByName(String key) {
        if (key == null) {
            return false;
        }
        String k = key.toLowerCase(Locale.ROOT);
        return SECRET_SUFFIXES.stream().anyMatch(k::endsWith);
    }
}

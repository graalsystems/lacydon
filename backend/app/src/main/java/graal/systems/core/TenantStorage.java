package graal.systems.core;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;

/**
 * A tenant's object storage settings, read from its metadata ({@code <prefix>-blob-storage-*}:
 * {@code libraries}, {@code projects}, {@code datalake}). A tenant without configured storage is not an
 * internal error (2026-10-03): {@code POST /libraries} returned 500 ({@code NullPointerException} on
 * {@code metadata.get(…).toString()}). Now 400 {@code TENANT_CONFIGURATION_ERROR}, the missing key
 * named in the log (never in the response: it would reveal the shape of the configuration).
 */
@Slf4j
public final class TenantStorage {

    private TenantStorage() {
    }

    /** The value, non-empty, or 400 {@code TENANT_CONFIGURATION_ERROR}. */
    public static String require(Metadata metadata, String key) {
        Object value = metadata == null ? null : metadata.any().get(key);
        if (value == null || value.toString().isBlank()) {
            log.warn("Tenant object storage not configured: metadata '{}' missing", key);
            throw SharedErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return value.toString();
    }

    /**
     * The first metadata missing for the storage {@code prefix} ({@code libraries}, {@code projects},
     * {@code datalake}) to be usable by the S3 adapter — type, bucket, keys, region —, or {@code null}.
     * To check BEFORE costly work (a SQL job that would read for minutes only to be unable to write anything).
     */
    public static String missing(Metadata metadata, String prefix) {
        for (String suffix : new String[]{"type", "bucket", "access-id", "access-secret", "region"}) {
            String key = prefix + "-blob-storage-" + suffix;
            Object value = metadata == null ? null : metadata.any().get(key);
            if (value == null || value.toString().isBlank()) {
                return key;
            }
        }
        return null;
    }

    /**
     * 400 {@code TENANT_CONFIGURATION_ERROR} that SAYS what is missing (the name of the storage and of the metadata,
     * never a value), for a message read by the user somewhere other than in an HTTP response: the failure reason of
     * a
     * run (prod, 2026-10-30: a SQL job failed on "Tenant is misconfigured", nothing more).
     */
    public static InternalException notConfigured(String prefix, String key) {
        return notConfigured(prefix, key, null);
    }

    /** Same, with what the caller can do ({@code hint} of the error), or {@code null}. */
    public static InternalException notConfigured(String prefix, String key, String hint) {
        log.warn("Tenant object storage '{}' not configured: metadata '{}' missing", prefix, key);
        Error error = SharedErrorCodes.TENANT_CONFIGURATION_ERROR.getError();
        error.setReason("object storage '%s' is not provisioned for this tenant (tenant metadata '%s' is missing)".formatted(prefix, key));
        error.setHint(hint);
        // The exception message is frozen at construction (Error.toString): everything is set BEFORE.
        return new InternalException(error);
    }

    /** The internal endpoint, else the public one, else {@code null} (not "": {@code URI.create("")} would fail). */
    public static String endpoint(Metadata metadata, String prefix) {
        for (String key : new String[]{prefix + "-blob-storage-endpoint-internal", prefix + "-blob-storage-endpoint"}) {
            Object value = metadata == null ? null : metadata.any().get(key);
            if (value != null && !value.toString().isBlank()) {
                return value.toString();
            }
        }
        return null;
    }
}

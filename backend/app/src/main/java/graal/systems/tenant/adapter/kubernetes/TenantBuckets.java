package graal.systems.tenant.adapter.kubernetes;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.config.PlatformDefaultConfig;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * The three buckets of a tenant, shared by {@link CephTenantPlatformAdapter} and
 * {@link MinioTenantPlatformAdapter}: {@code <id>-libraries}, {@code <id>-projects} and, since
 * 2026-10-30, {@code <id>-datalake}.
 *
 * <h2>The lake was provisioned by no adapter</h2>
 * <p>Noted on prod on 2026-10-30 (SQL job {@code 3767838d} of {@code graal-admin}): {@code /data} and the
 * file output of a SQL job returned {@code TENANT_CONFIGURATION_ERROR} on every tenant. The lake now
 * follows the model of the two others (same users, same sealed keys, ADR 0015), with two
 * differences:</p>
 * <ul>
 *   <li><strong>its settings ({@code type}, region, endpoints, path-style, TLS) are written on the
 *       tenant</strong>, not set at read time like those of {@code libraries}/{@code projects}
 *       ({@link PlatformDefaultConfig#METADATA_KEYS}). A {@code datalake-blob-storage-type=s3} set at
 *       read time on a tenant WITHOUT a bucket would send {@code DataManager} and the hadoop templates to a
 *       missing bucket; written at provisioning, the type says that the lake exists;</li>
 *   <li><strong>a lake set up by hand (dev) is respected</strong>: its bucket and its endpoint are the ones
 *       exercised, and keys that work there are never touched. A lake of a type other than
 *       {@code s3} is not ours: ignored.</li>
 * </ul>
 */
@Slf4j
final class TenantBuckets {

    static final String LIBRARIES = "libraries";
    static final String PROJECTS = "projects";
    static final String DATALAKE = "datalake";
    static final List<String> PREFIXES = List.of(LIBRARIES, PROJECTS, DATALAKE);

    /** The lake settings written on the tenant (never the keys, which are sealed separately). */
    static final List<String> DATALAKE_SETTINGS = List.of("type", "region", "path-style-access", "ssl",
            "endpoint-internal", "endpoint");

    private TenantBuckets() {
    }

    static String key(String prefix, String suffix) {
        return prefix + "-blob-storage-" + suffix;
    }

    /** The bucket that the adapter creates: {@code <id>-<prefix>}. */
    static String ours(Tenant tenant, String prefix) {
        return tenant.getId() + "-" + prefix;
    }

    /**
     * The bucket on which the keys in place are exercised: for the lake, that of the metadata if there is one (set
     * up by hand on dev); otherwise ours. {@code libraries}/{@code projects}: always ours (unchanged).
     */
    static String inPlace(Tenant tenant, String prefix) {
        if (DATALAKE.equals(prefix)) {
            Object bucket = value(tenant, key(prefix, "bucket"));
            if (bucket != null) {
                return bucket.toString();
            }
        }
        return ours(tenant, prefix);
    }

    /** A lake declared of a type other than {@code s3}: no S3 adapter serves it, it is not ours. */
    static boolean foreignDatalake(Tenant tenant) {
        Object type = value(tenant, key(DATALAKE, "type"));
        if (type != null && !"s3".equals(type.toString())) {
            log.warn("Tenant {}: lake of type '{}', not 's3' — not provisioned, left as is", tenant.getId(), type);
            return true;
        }
        return false;
    }

    /**
     * Completes the MISSING lake settings with those of the platform, without overwriting any. Returns the keys
     * set.
     */
    static List<String> completeDatalakeSettings(Tenant tenant, PlatformDefaultConfig config) {
        List<String> written = new ArrayList<>();
        for (String suffix : DATALAKE_SETTINGS) {
            String key = key(DATALAKE, suffix);
            String platform = platformValue(config, suffix);
            if (value(tenant, key) == null && platform != null) {
                tenant.getMetadata().set(key, platform);
                written.add(key);
            }
        }
        return written;
    }

    /**
     * The platform's settings, in place of the tenant's: only when we (re)create the lake on
     * the platform's storage (keys absent or REFUSED), otherwise the new keys would go to an
     * endpoint set by hand. Returns the keys whose value changed (names, never the values).
     */
    static List<String> platformDatalakeSettings(Tenant tenant, PlatformDefaultConfig config) {
        List<String> replaced = new ArrayList<>();
        for (String suffix : DATALAKE_SETTINGS) {
            String key = key(DATALAKE, suffix);
            String platform = platformValue(config, suffix);
            if (platform == null) {
                continue;
            }
            Object before = value(tenant, key);
            if (before != null && !before.toString().equals(platform)) {
                replaced.add(key);
            }
            tenant.getMetadata().set(key, platform);
        }
        if (!replaced.isEmpty()) {
            log.warn("Tenant {}: lake recreated on the platform's storage, settings replaced: {}", tenant.getId(), replaced);
        }
        return replaced;
    }

    /** Platform value ({@code platform.default.metadatas.datalake-blob-storage-*}); type defaults to {@code s3}. */
    private static String platformValue(PlatformDefaultConfig config, String suffix) {
        String value = config.getMetadatas() == null ? null : config.getMetadatas().get(key(DATALAKE, suffix));
        if (value == null || value.isBlank()) {
            return "type".equals(suffix) ? "s3" : null;
        }
        return value;
    }

    private static Object value(Tenant tenant, String key) {
        Metadata metadata = tenant.getMetadata();
        Object value = metadata == null ? null : metadata.any().get(key);
        return value == null || value.toString().isBlank() ? null : value;
    }
}

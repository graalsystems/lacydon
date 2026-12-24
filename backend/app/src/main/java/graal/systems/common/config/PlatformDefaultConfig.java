package graal.systems.common.config;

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

import com.google.common.collect.Lists;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
@ConfigurationProperties(prefix = "platform.default")
@Data
public class PlatformDefaultConfig {

    /**
     * Metadata set by default on EVERY tenant read ({@code R2dbcTenantRegistryAdapterImpl},
     * the three {@code *TenantPlatformAdapter}).
     *
     * <p>S3 — <strong>initialized, and this is not a detail</strong>. The value came from
     * {@code platform-tenant.yml}, a file the monolith no longer loads: the map was therefore
     * {@code null}, and the first {@code getMetadatas().get(key)} threw a
     * {@code NullPointerException}. Measured on the image, against a real database:
     * {@code GET /api/v1/tenants/graal-admin?attribute=realm} → <strong>500</strong>,
     * "Cannot invoke "java.util.Map.get(Object)" because the return value of
     * PlatformDefaultConfig.getMetadatas() is null". No tenant could be read, neither by the
     * login page nor by the issuer resolver — hence no authenticated call either.</p>
     *
     * <p>An empty map means "no platform default": each tenant keeps its
     * own metadata. To set some, {@code platform.default.metadatas.<key>}.</p>
     */
    private Map<String, String> metadatas = new HashMap<>();

    public static final List<String> METADATA_KEYS = Lists.newArrayList(
            // The lake (`datalake-blob-storage-*`) is NOT set at read time (2026-10-30): a `type=s3` on a
            // tenant without a bucket would send DataManager and the hadoop templates to a missing bucket. Its settings
            // (`platform.default.metadatas.datalake-*`) are written on the tenant by the storage adapter
            // that creates `<id>-datalake` (TenantBuckets): the presence of the type says that the lake exists.
            "vault-endpoint",
            "vault-token",
            "libraries-blob-storage-type",
            "libraries-blob-storage-access-id",
            "libraries-blob-storage-access-secret",
            "libraries-blob-storage-region",
            "libraries-blob-storage-path-style-access",
            "libraries-blob-storage-ssl",
            "libraries-blob-storage-endpoint-internal",
            "libraries-blob-storage-endpoint",
            "projects-blob-storage-type",
            "projects-blob-storage-access-id",
            "projects-blob-storage-access-secret",
            "projects-blob-storage-region",
            "projects-blob-storage-path-style-access",
            "projects-blob-storage-ssl",
            "projects-blob-storage-endpoint-internal",
            "projects-blob-storage-endpoint",
            "api-endpoint",
            "api-endpoint-internal",
            "metastore-endpoint",
            "streaming-endpoint",
            "logging-type",
            "logging-endpoint",
            "logging-username",
            "logging-password",
            "metric-storage-type",
            "metric-storage-query-endpoint-internal",
            "metric-storage-write-endpoint",
            "metric-storage-username",
            "metric-storage-password",
//            "registry-type",
//            "registry-endpoint",
//            "registry-endpoint-internal",
//            "registry-endpoint-options",
//            "registry-username", "registry-password",
            "notification-mail-from",
            "notification-mail-username",
            "notification-mail-password",
            "notification-mail-host",
            "notification-mail-port"
    );
}

package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.SharedErrorCodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The object storage of an infrastructure that carries MANAGED buckets: read in the infrastructure
 * metadata (keys {@code custom-blob-storage-*}).
 *
 * <p>Prod, 2026-10-30 (trace db22a7d40c623f6717e1876056d40770): {@code POST /buckets} of a managed bucket on an
 * infrastructure WITHOUT metadata came out as 500 ({@code getMetadata().any()} on {@code null}) — and AFTER
 * writing the bucket row and its two key secrets. Now {@link #require} is read BEFORE any
 * write and returns 400 {@code INFRASTRUCTURE_CONFIGURATION_ERROR} that names the infrastructure and each
 * missing key
 * (names, never a value). {@link #endpointOf} and {@link #regionOf} are the tolerant read for displaying
 * a bucket: an incomplete infrastructure does not bring down the bucket list.</p>
 */
public record ManagedBucketStorage(String endpoint, String accessId, String accessSecret) {

    public static final String ENDPOINT = "custom-blob-storage-endpoint-internal";
    public static final String ACCESS_ID = "custom-blob-storage-access-id";
    public static final String ACCESS_SECRET = "custom-blob-storage-access-secret";
    public static final String REGION = "custom-blob-storage-region";
    public static final String PATH_STYLE_ACCESS = "custom-blob-storage-path-style-access";
    /** The storage discriminator (2026-10-30): {@link #TYPE_MINIO} by default, {@link #TYPE_CEPH} for an RGW. */
    public static final String TYPE = "custom-blob-storage-type";
    public static final String TYPE_MINIO = "minio";
    public static final String TYPE_CEPH = "ceph";
    static final List<String> TYPES = List.of(TYPE_MINIO, TYPE_CEPH);

    /**
     * The one storage account the platform creates with a managed bucket, and the only one it deletes with it: the name
     * is computed here for both, so that they cannot drift.
     */
    public static String accountName(String tenantId, String bucketId) {
        return tenantId + "-" + bucketId;
    }

    /** What storage administration requires; explicit 400 otherwise. */
    public static ManagedBucketStorage require(Infrastructure infrastructure) {
        Map<String, Object> metadata = infrastructure.getMetadata() == null ? Map.of() : infrastructure.getMetadata().any();
        List<String> missing = new ArrayList<>();
        String endpoint = text(metadata, ENDPOINT, missing);
        String accessId = text(metadata, ACCESS_ID, missing);
        String accessSecret = text(metadata, ACCESS_SECRET, missing);
        if (!missing.isEmpty()) {
            throw SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException(
                    "infrastructure " + infrastructure.getId() + " cannot host managed buckets, its metadata lacks " + String.join(", ", missing));
        }
        return new ManagedBucketStorage(endpoint, accessId, accessSecret);
    }

    /**
     * The storage type that carries managed buckets: {@code minio} (MinIO administration API) or
     * {@code ceph} (RGW administration API, {@code <endpoint>/admin}). Absent: {@code minio}, the
     * behavior from before the key (2026-10-30). Unknown: explicit 400, before any write.
     */
    public static String typeOf(Infrastructure infrastructure) {
        String type = value(infrastructure, TYPE);
        if (type == null) {
            return TYPE_MINIO;
        }
        String normalized = type.strip().toLowerCase(Locale.ROOT);
        if (!TYPES.contains(normalized)) {
            throw SharedErrorCodes.INFRASTRUCTURE_CONFIGURATION_ERROR.wrapAsException(
                    "infrastructure " + infrastructure.getId() + " declares " + TYPE + "=" + type + ", expected one of " + String.join(", ", TYPES));
        }
        return normalized;
    }

    public static String endpointOf(Infrastructure infrastructure) {
        return value(infrastructure, ENDPOINT);
    }

    public static String regionOf(Infrastructure infrastructure) {
        return value(infrastructure, REGION);
    }

    public static boolean pathStyleAccessOf(Infrastructure infrastructure) {
        return Boolean.parseBoolean(value(infrastructure, PATH_STYLE_ACCESS));
    }

    private static String value(Infrastructure infrastructure, String key) {
        if (infrastructure == null || infrastructure.getMetadata() == null) {
            return null;
        }
        Object value = infrastructure.getMetadata().any().get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static String text(Map<String, Object> metadata, String key, List<String> missing) {
        Object value = metadata.get(key);
        if (value == null || value.toString().isBlank()) {
            missing.add(key);
            return null;
        }
        return value.toString();
    }

    /** Never the secret in a log or a trace. */
    @Override
    public String toString() {
        return "ManagedBucketStorage[endpoint=" + this.endpoint + ", accessId=" + this.accessId + "]";
    }
}

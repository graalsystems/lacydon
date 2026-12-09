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
 * Le stockage objet d'une infrastructure qui porte des buckets GÉRÉS : lu dans les métadonnées de
 * l'infrastructure (clés {@code custom-blob-storage-*}).
 *
 * <p>Prod, 2026-10-30 (trace db22a7d40c623f6717e1876056d40770) : {@code POST /buckets} d'un bucket géré sur une
 * infrastructure SANS métadonnées sortait en 500 ({@code getMetadata().any()} sur {@code null}) — et APRÈS
 * l'écriture de la ligne du bucket et de ses deux secrets de clés. Désormais {@link #require} est lu AVANT toute
 * écriture et rend 400 {@code INFRASTRUCTURE_CONFIGURATION_ERROR} qui nomme l'infrastructure et chaque clé absente
 * (des noms, jamais une valeur). {@link #endpointOf} et {@link #regionOf} sont la lecture tolérante de l'affichage
 * d'un bucket : une infrastructure incomplète ne fait pas tomber la liste des buckets.</p>
 */
public record ManagedBucketStorage(String endpoint, String accessId, String accessSecret) {

    public static final String ENDPOINT = "custom-blob-storage-endpoint-internal";
    public static final String ACCESS_ID = "custom-blob-storage-access-id";
    public static final String ACCESS_SECRET = "custom-blob-storage-access-secret";
    public static final String REGION = "custom-blob-storage-region";
    public static final String PATH_STYLE_ACCESS = "custom-blob-storage-path-style-access";
    /** Le discriminant du stockage (2026-10-30) : {@link #TYPE_MINIO} par défaut, {@link #TYPE_CEPH} pour un RGW. */
    public static final String TYPE = "custom-blob-storage-type";
    public static final String TYPE_MINIO = "minio";
    public static final String TYPE_CEPH = "ceph";
    static final List<String> TYPES = List.of(TYPE_MINIO, TYPE_CEPH);

    /** Ce que l'administration du stockage exige ; 400 nommé sinon. */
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
     * Le type de stockage qui porte les buckets gérés : {@code minio} (API d'administration MinIO) ou
     * {@code ceph} (API d'administration du RGW, {@code <endpoint>/admin}). Absent : {@code minio}, le
     * comportement d'avant la clé (2026-10-30). Inconnu : 400 nommé, avant toute écriture.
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

    /** Jamais le secret dans un journal ni une trace. */
    @Override
    public String toString() {
        return "ManagedBucketStorage[endpoint=" + this.endpoint + ", accessId=" + this.accessId + "]";
    }
}

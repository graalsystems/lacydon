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
 * Les trois buckets d'un locataire, partagés par {@link CephTenantPlatformAdapter} et
 * {@link MinioTenantPlatformAdapter} : {@code <id>-libraries}, {@code <id>-projects} et, depuis le
 * 2026-10-30, {@code <id>-datalake}.
 *
 * <h2>Le lac n'était provisionné par aucun adaptateur</h2>
 * <p>Relevé en prod le 2026-10-30 (job SQL {@code 3767838d} de {@code graal-admin}) : {@code /data} et la
 * sortie fichier d'un job SQL rendaient {@code TENANT_CONFIGURATION_ERROR} sur tout locataire. Le lac suit
 * désormais le modèle des deux autres (mêmes utilisateurs, mêmes clés scellées, ADR 0015), avec deux
 * différences :</p>
 * <ul>
 *   <li><strong>ses réglages ({@code type}, région, endpoints, path-style, TLS) sont écrits sur le
 *       locataire</strong>, pas posés à la lecture comme ceux de {@code libraries}/{@code projects}
 *       ({@link PlatformDefaultConfig#METADATA_KEYS}). Un {@code datalake-blob-storage-type=s3} posé à la
 *       lecture sur un locataire SANS bucket enverrait {@code DataManager} et les gabarits hadoop sur un
 *       bucket absent ; écrit au provisionnement, le type dit que le lac existe ;</li>
 *   <li><strong>un lac posé à la main (dev) est respecté</strong> : son bucket et son endpoint sont ceux
 *       qu'on éprouve, et des clés qui y marchent ne sont jamais touchées. Un lac d'un autre type que
 *       {@code s3} n'est pas à nous : ignoré.</li>
 * </ul>
 */
@Slf4j
final class TenantBuckets {

    static final String LIBRARIES = "libraries";
    static final String PROJECTS = "projects";
    static final String DATALAKE = "datalake";
    static final List<String> PREFIXES = List.of(LIBRARIES, PROJECTS, DATALAKE);

    /** Les réglages du lac écrits sur le locataire (jamais les clés, qui sont scellées à part). */
    static final List<String> DATALAKE_SETTINGS = List.of("type", "region", "path-style-access", "ssl",
            "endpoint-internal", "endpoint");

    private TenantBuckets() {
    }

    static String key(String prefix, String suffix) {
        return prefix + "-blob-storage-" + suffix;
    }

    /** Le bucket que l'adaptateur crée : {@code <id>-<préfixe>}. */
    static String ours(Tenant tenant, String prefix) {
        return tenant.getId() + "-" + prefix;
    }

    /**
     * Le bucket dont on éprouve les clés en place : pour le lac, celui des métadonnées s'il y en a un (posé à
     * la main en dev) ; sinon le nôtre. {@code libraries}/{@code projects} : toujours le nôtre (inchangé).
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

    /** Un lac déclaré d'un autre type que {@code s3} : aucun adaptateur S3 ne le sert, il n'est pas à nous. */
    static boolean foreignDatalake(Tenant tenant) {
        Object type = value(tenant, key(DATALAKE, "type"));
        if (type != null && !"s3".equals(type.toString())) {
            log.warn("Locataire {} : lac de type « {} », pas « s3 » — non provisionné, laissé tel quel", tenant.getId(), type);
            return true;
        }
        return false;
    }

    /**
     * Complète les réglages du lac ABSENTS par ceux de la plateforme, sans en écraser aucun. Rend les clés
     * posées.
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
     * Les réglages de la plateforme, à la place de ceux du locataire : seulement quand on (re)crée le lac sur
     * le stockage de la plateforme (clés absentes ou REFUSÉES), sinon les nouvelles clés iraient vers un
     * endpoint posé à la main. Rend les clés dont la valeur a changé (noms, jamais les valeurs).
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
            log.warn("Locataire {} : lac recréé sur le stockage de la plateforme, réglages remplacés : {}", tenant.getId(), replaced);
        }
        return replaced;
    }

    /** Valeur de plateforme ({@code platform.default.metadatas.datalake-blob-storage-*}) ; le type vaut {@code s3} par défaut. */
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

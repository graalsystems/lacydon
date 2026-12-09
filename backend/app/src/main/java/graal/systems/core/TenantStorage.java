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
 * Les réglages de stockage objet d'un locataire, lus dans ses métadonnées ({@code <préfixe>-blob-storage-*} :
 * {@code libraries}, {@code projects}, {@code datalake}). Un locataire sans stockage configuré n'est pas une
 * erreur interne (2026-10-03) : {@code POST /libraries} rendait 500 ({@code NullPointerException} sur
 * {@code metadata.get(…).toString()}). Désormais 400 {@code TENANT_CONFIGURATION_ERROR}, la clé manquante
 * nommée dans le journal (jamais dans la réponse : elle dirait la forme de la configuration).
 */
@Slf4j
public final class TenantStorage {

    private TenantStorage() {
    }

    /** La valeur, non vide, ou 400 {@code TENANT_CONFIGURATION_ERROR}. */
    public static String require(Metadata metadata, String key) {
        Object value = metadata == null ? null : metadata.any().get(key);
        if (value == null || value.toString().isBlank()) {
            log.warn("Stockage objet du locataire non configuré : métadonnée « {} » absente", key);
            throw SharedErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
        }
        return value.toString();
    }

    /**
     * La première métadonnée qui manque pour que le stockage {@code prefix} ({@code libraries}, {@code projects},
     * {@code datalake}) soit utilisable par l'adaptateur S3 — type, bucket, clés, région —, ou {@code null}.
     * Pour vérifier AVANT un travail coûteux (un job SQL qui lirait des minutes pour ne rien pouvoir écrire).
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
     * 400 {@code TENANT_CONFIGURATION_ERROR} qui DIT ce qui manque (le nom du stockage et de la métadonnée, jamais
     * une valeur), pour un message lu par l'utilisateur ailleurs que dans une réponse HTTP : le motif d'échec d'un
     * run (prod, 2026-10-30 : un job SQL échouait sur « Tenant is misconfigured », sans plus).
     */
    public static InternalException notConfigured(String prefix, String key) {
        return notConfigured(prefix, key, null);
    }

    /** Idem, avec ce que l'appelant peut faire ({@code hint} de l'erreur), ou {@code null}. */
    public static InternalException notConfigured(String prefix, String key, String hint) {
        log.warn("Stockage objet « {} » du locataire non configuré : métadonnée « {} » absente", prefix, key);
        Error error = SharedErrorCodes.TENANT_CONFIGURATION_ERROR.getError();
        error.setReason("object storage '%s' is not provisioned for this tenant (tenant metadata '%s' is missing)".formatted(prefix, key));
        error.setHint(hint);
        // Le message de l'exception est figé à la construction (Error.toString) : tout est posé AVANT.
        return new InternalException(error);
    }

    /** L'endpoint interne, à défaut public, à défaut {@code null} (pas « » : {@code URI.create("")} échouerait). */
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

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
 * Une clé de métadonnées est SECRÈTE par son nom (ADR 0015) : scellée à l'écriture, même NOUVELLE, et
 * caviardée à la lecture. Règle écrite le 2026-10-03 pour les métadonnées d'un locataire
 * ({@code TenantMetadataSecrets}), étendue le 2026-10-30 à celles d'une infrastructure
 * ({@code custom-blob-storage-access-secret}, le secret d'administration S3 des buckets gérés, était en
 * clair). Une seule règle pour les deux, ici.
 */
public final class SecretMetadataKeys {

    public static final List<String> SECRET_SUFFIXES = List.of("-access-id", "-access-secret", "-secret", "-password", "-token");

    /** Ce qu'une réponse de l'API montre à la place d'une valeur secrète : qu'elle existe, jamais laquelle. */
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

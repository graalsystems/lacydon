package graal.systems.system;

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

import lombok.Data;

import java.util.regex.Pattern;

/**
 * Un bucket Azure Blob déclaré par l'utilisateur. {@code path} désigne le compte, le conteneur et une base
 * facultative ({@link AzureBlobLocation}). Deux authentifications, l'une OU l'autre :
 * <ul>
 *   <li>le principal de service Entra ID ({@code tenantId}, {@code clientId}, {@code clientSecret}) ;</li>
 *   <li>la clé du compte de stockage ({@code accountKey}, addition du 2026-10-27, NON_EMPTY).</li>
 * </ul>
 * Après {@code POST /buckets}, {@code clientId}, {@code clientSecret} et {@code accountKey} ne portent plus
 * la valeur mais l'IDENTIFIANT du secret du coffre du locataire qui la garde ({@code BucketManager}).
 * {@code subscriptionId} n'est lu par personne (le plan de données n'en a pas besoin).
 */
@Data
public class AzureUri extends Uri {

    /** Un identifiant de tenant Entra ID : un GUID ou un nom de domaine, jamais un morceau d'URL. */
    private static final Pattern TENANT_ID = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,62})(?:\\.[A-Za-z0-9-]{1,63}){0,8}$");

    private String clientId;
    private String clientSecret;
    private String subscriptionId;
    private String tenantId;
    private String accountKey;

    /** Vrai pour une clé de compte de stockage : du base64 non vide (64 octets chez Azure). */
    public static boolean isAccountKey(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            return java.util.Base64.getDecoder().decode(value.strip()).length > 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Vrai pour un GUID ou un nom de domaine (l'identifiant entre dans l'URL du jeton Entra ID). */
    public static boolean isTenantId(String value) {
        return value != null && value.length() <= 253 && TENANT_ID.matcher(value).matches();
    }
}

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
 * An Azure Blob bucket declared by the user. {@code path} designates the account, the container and an optional
 * base ({@link AzureBlobLocation}). Two authentications, one OR the other:
 * <ul>
 *   <li>the Entra ID service principal ({@code tenantId}, {@code clientId}, {@code clientSecret});</li>
 *   <li>the storage account key ({@code accountKey}, added on 2026-10-27, NON_EMPTY).</li>
 * </ul>
 * After {@code POST /buckets}, {@code clientId}, {@code clientSecret} and {@code accountKey} no longer carry
 * the value but the IDENTIFIER of the tenant vault secret that keeps it ({@code BucketManager}).
 * {@code subscriptionId} is read by nobody (the data plane does not need it).
 */
@Data
public class AzureUri extends Uri {

    /** An Entra ID tenant identifier: a GUID or a domain name, never a piece of URL. */
    private static final Pattern TENANT_ID = Pattern.compile("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,62})(?:\\.[A-Za-z0-9-]{1,63}){0,8}$");

    private String clientId;
    private String clientSecret;
    private String subscriptionId;
    private String tenantId;
    private String accountKey;

    /** True for a storage account key: non-empty base64 (64 bytes at Azure). */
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

    /** True for a GUID or a domain name (the identifier goes into the URL of the Entra ID token). */
    public static boolean isTenantId(String value) {
        return value != null && value.length() <= 253 && TENANT_ID.matcher(value).matches();
    }
}

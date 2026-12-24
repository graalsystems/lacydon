package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.time.Instant;

/**
 * The SCIM configuration of a tenant (ADR 0121, {@code s_iam.scim_configuration}): the SHA-256 DIGEST (hex) of
 * its
 * token, never the token; its last four characters; the linking identity provider (its id is
 * the Keycloak alias); the dates. Without a digest, SCIM is not armed: no token is accepted.
 *
 * @param tenantId           the tenant
 * @param tokenHash          SHA-256 digest of the token, in lower-case hexadecimal; {@code null}: not armed
 * @param tokenLast4         the last four characters of the token
 * @param identityProviderId the linking identity provider, {@code null}: no federated link set
 * @param created            creation of the configuration
 * @param updated            last modification
 * @param tokenRotated       last creation or rotation of the token
 * @param lastUsed           last authenticated SCIM call (to the minute)
 */
public record ScimConfiguration(String tenantId, String tokenHash, String tokenLast4, String identityProviderId,
                                Instant created, Instant updated, Instant tokenRotated, Instant lastUsed) {

    /** True if a token is accepted. */
    public boolean armed() {
        return this.tokenHash != null && !this.tokenHash.isEmpty();
    }

    /** The configuration of a tenant that has none: not armed, without a provider. */
    public static ScimConfiguration none(String tenantId) {
        return new ScimConfiguration(tenantId, null, null, null, null, null, null, null);
    }
}

package graal.systems.iam;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

/**
 * The link of a realm account to an identity of a brokered provider (Keycloak: {@code federated-identity}).
 *
 * @param identityProvider the alias of the provider in the realm (the graal id of the provider)
 * @param userId           the identity at the provider; for {@code microsoft}, the Entra objectId
 * @param userName         the name at the provider (informative)
 */
public record FederatedIdentityLink(String identityProvider, String userId, String userName) {
}

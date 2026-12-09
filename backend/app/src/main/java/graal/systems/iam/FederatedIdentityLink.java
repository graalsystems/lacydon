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
 * Le lien d'un compte du realm à une identité d'un fournisseur courtier (Keycloak : {@code federated-identity}).
 *
 * @param identityProvider l'alias du fournisseur dans le realm (l'identifiant graal du fournisseur)
 * @param userId           l'identité chez le fournisseur ; pour {@code microsoft}, l'objectId Entra
 * @param userName         le nom chez le fournisseur (informatif)
 */
public record FederatedIdentityLink(String identityProvider, String userId, String userName) {
}

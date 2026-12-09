package graal.systems.core;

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

public interface SharedConstants {
    String ADMIN_TENANT = "graal-admin";
    String ADMIN_REALM = "admin";
    String ADMIN_REALM_FULL = "realms/" + ADMIN_REALM;

    /**
     * Alias du fournisseur d'identite pose par {@code graal-api} dans chaque realm tenant et qui
     * pointe sur le realm plateforme. C'est lui, et lui seul, que Keycloak utilise dans
     * {@code /realms/<realm>/broker/<alias>/token}.
     *
     * <p>S3 : le provisionnement creait l'alias {@code admin} avec le <em>nom d'affichage</em>
     * {@code keycloak-admin}, et le resolveur d'authentification allait chercher
     * {@code /broker/keycloak-admin/token}. Keycloak route sur l'alias, pas sur le nom
     * d'affichage : l'appel repondait 404, silencieusement, et l'elevation « administrateur
     * plateforme » dans un realm tenant n'a donc jamais pu fonctionner. Une seule constante
     * desormais, citee des deux cotes.</p>
     */
    String ADMIN_IDP_ALIAS = "admin";

    /**
     * Role de realm pose par un mappeur d'IdP (« hardcoded role », FORCE a chaque connexion) sur tout
     * utilisateur federe depuis le realm {@link #ADMIN_REALM} : il figure dans {@code realm_access.roles}
     * du jeton du locataire. C'est un INDICE (un administrateur du locataire peut aussi l'attribuer a la
     * main) ; la preuve reste l'echange de jeton du broker, cote serveur.
     */
    String ADMIN_IDP_ROLE = "graal-platform-admin";
}

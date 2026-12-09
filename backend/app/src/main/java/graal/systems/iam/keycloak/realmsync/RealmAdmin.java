package graal.systems.iam.keycloak.realmsync;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

/**
 * Ce que la réconciliation du realm demande à l'API d'administration de Keycloak — rien d'autre.
 * Des documents JSON ENTIERS, relus puis renvoyés : un PUT Keycloak sans le reste de la
 * représentation la remplacerait (piège consigné dans {@code dev/CLAUDE.md}).
 */
public interface RealmAdmin {

    /** Les noms de tous les realms (y compris {@code master}). Vide par défaut : les doubles de test n'en ont pas. */
    default List<String> realms() {
        return List.of();
    }

    ObjectNode realm(String realm);

    void updateRealm(String realm, ObjectNode representation);

    Optional<ObjectNode> client(String realm, String clientId);

    void updateClient(String realm, String id, ObjectNode representation);

    void createClient(String realm, ObjectNode representation);

    Optional<ObjectNode> role(String realm, String name);

    void updateRole(String realm, String name, ObjectNode representation);

    void createRole(String realm, ObjectNode representation);
}

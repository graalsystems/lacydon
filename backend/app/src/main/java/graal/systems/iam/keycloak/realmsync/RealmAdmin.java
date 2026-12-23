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
 * What the realm reconciliation asks of Keycloak's administration API — nothing else.
 * WHOLE JSON documents, read then sent back: a Keycloak PUT without the rest of the
 * representation would replace it (trap recorded in {@code dev/CLAUDE.md}).
 */
public interface RealmAdmin {

    /** The names of all the realms ({@code master} included). Empty by default: the test doubles have none. */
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

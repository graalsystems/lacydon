package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DataWarehouse;

import java.net.URI;

/** Where the dedicated engine of a warehouse answers, and the one certificate it is trusted with. */
interface SqlEngineAddresses {

    record Address(URI base, String certificate) {
    }

    /** @throws IllegalStateException when the warehouse names no address graal-api may reach */
    Address of(DataWarehouse warehouse);
}

package graal.systems.app.architecture.fixtures.system.storage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.architecture.fixtures.system.port.PortOnDomain;

/** A fixture that breaks nothing: an adapter holds a port, and its own neighbour. */
public class StorageOnPort {

    PortOnDomain port;
    StorageOnJdbc neighbour;
}

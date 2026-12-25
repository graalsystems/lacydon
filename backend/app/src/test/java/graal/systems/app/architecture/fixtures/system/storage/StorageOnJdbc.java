package graal.systems.app.architecture.fixtures.system.storage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.architecture.fixtures.system.jdbc.JdbcStore;

/** A fixture that breaks rule 3 on purpose: one adapter holds another. */
public class StorageOnJdbc {

    JdbcStore store;
}

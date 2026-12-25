package graal.systems.app.architecture.fixtures.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.architecture.fixtures.system.jdbc.JdbcStore;

/** A fixture that breaks rule 1 on purpose: the domain holds an adapter. */
public class DomainOnAdapter {

    JdbcStore store;
}

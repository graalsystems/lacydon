package graal.systems.app.architecture.fixtures.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.architecture.fixtures.system.domain.DomainOnAdapter;

/** A fixture that breaks rule 2 on purpose: a port holds the domain. */
public class PortOnDomain {

    DomainOnAdapter domain;
}

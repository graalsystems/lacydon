package graal.systems.system.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.OozieImportReport;
import graal.systems.system.OozieImportRequest;
import graal.systems.system.Project;
import reactor.core.publisher.Mono;

/** The import of an Oozie application into a project (ADR 0105, lot H5). */
public interface OozieImportInputPort {

    /** Permission to write the project checked BEFORE reading the body; dry run by default. */
    Mono<OozieImportReport> importOozie(Tenant tenant, Project project, Mono<OozieImportRequest> body);
}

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

/** L'import d'une application Oozie dans un projet (ADR 0105, lot H5). */
public interface OozieImportInputPort {

    /** Droit d'écrire le projet vérifié AVANT la lecture du corps ; essai à blanc par défaut. */
    Mono<OozieImportReport> importOozie(Tenant tenant, Project project, Mono<OozieImportRequest> body);
}

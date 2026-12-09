package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/** {@code POST /projects/{project_id}/imports/oozie} (ADR 0105, lot H5). */
@Configuration
public class OozieImportRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> oozieImportApiRouterFunction(OozieImportHandler handler, RangerImportHandler ranger) {
        return RouterFunctions.route()
                .POST(Constants.V1 + "/projects/{project_id}/imports/oozie", handler::importOozie)
                // ADR 0105, lot H9 : l'import Ranger, des propositions d'affectations (essai à blanc seulement).
                .POST(Constants.V1 + "/projects/{project_id}/imports/ranger", ranger::importRanger)
                .build();
    }
}

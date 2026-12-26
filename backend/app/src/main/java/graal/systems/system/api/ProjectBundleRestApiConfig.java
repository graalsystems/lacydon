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

/** The export and the import of a project's definitions (ADR 0137). */
@Configuration
public class ProjectBundleRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> projectBundleApiRouterFunction(ProjectBundleHandler handler) {
        return RouterFunctions.route()
                .GET(Constants.V1 + "/projects/{project_id}/export", handler::exportProject)
                .POST(Constants.V1 + "/projects/{project_id}/imports/project", handler::importProject)
                .build();
    }
}

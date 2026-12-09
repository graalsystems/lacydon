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

/** Le routeur du lignage, de la qualité et de l'aperçu par étape (lot L07), sous le drapeau de {@link RestApiConfig}. */
@Configuration
public class LineageRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> lineageApiRouterFunction(LineageHandler handler, LowCodePreviewHandler previews) {
        return RouterFunctions.route()
                .GET(Constants.V1 + "/lineage/datasets", handler::findDatasets)
                .GET(Constants.V1 + "/lineage/graph", handler::findGraph)
                .GET(Constants.V1 + "/jobs/{job_id}/runs/{run_id}/lineage", handler::findRunLineage)
                .GET(Constants.V1 + "/jobs/{job_id}/runs/{run_id}/quality", handler::findRunQuality)
                // F2.4 : l'aperçu par étape d'un DAG low-code, sur un run éphémère.
                .POST(Constants.V1 + "/jobs/{job_id}/previews", previews::createPreview)
                .GET(Constants.V1 + "/jobs/{job_id}/previews/{preview_id}", previews::findPreview)
                .build();
    }
}

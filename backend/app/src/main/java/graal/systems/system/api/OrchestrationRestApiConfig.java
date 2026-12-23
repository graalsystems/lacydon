// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.system.PlannedJob;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The orchestration router (2026-10-06 then 2026-10-10, `complete/orchestration`): the backfills
 * of a job or a workflow (create, list, read, cancel) and the step attempts of a workflow
 * run, the event triggers. Additive operations of the contract. Scanned with the
 * {@code graal.systems.system.api} package by {@link RestApiConfig}, hence under the same flag
 * ({@code graal.system.rest-api.enabled}), like {@link SocialRestApiConfig}. The contract declares
 * {@code application/json}: no media type predicate.
 */
@Configuration
public class OrchestrationRestApiConfig {

    @Bean
    public RouterFunction<ServerResponse> orchestrationApiRouterFunction(BackfillHandler backfillHandler, TriggerHandler triggerHandler,
                                                                       WorkflowStepsHandler workflowStepsHandler) {
        RouterFunctions.Builder routes = RouterFunctions.route();
        for (String kind : new String[]{PlannedJob.JOB, PlannedJob.WORKFLOW}) {
            String base = Constants.V1 + "/" + kind + "s/{" + kind + "_id}/backfills";
            routes.POST(base, request -> backfillHandler.createBackfill(request, kind))
                    .GET(base, request -> backfillHandler.findBackfills(request, kind))
                    .GET(base + "/{backfill_id}", request -> backfillHandler.findBackfill(request, kind))
                    .DELETE(base + "/{backfill_id}", request -> backfillHandler.cancelBackfill(request, kind));
        }
        routes.GET(Constants.V1 + "/workflows/{workflow_id}/runs/{run_id}/steps", backfillHandler::findRunSteps);
        // ADR 0102 (2026-11-03): decision of an approval step, validation of a definition.
        routes.POST(Constants.V1 + "/workflows/{workflow_id}/runs/{run_id}/steps/{task_name}/decision", workflowStepsHandler::decide)
                .POST(Constants.V1 + "/projects/{project_id}/workflows/validate", workflowStepsHandler::validate)
                .GET(Constants.V1 + "/workflows/{workflow_id}/revisions", workflowStepsHandler::revisions)
                .GET(Constants.V1 + "/workflows/{workflow_id}/revisions/{revision}", workflowStepsHandler::revision);
        // Event triggers (2026-10-10, F3.11). The webhook is PUBLIC (GraalSecurityConfig).
        routes.GET(Constants.V1 + "/projects/{project_id}/triggers", triggerHandler::findTriggers)
                .POST(Constants.V1 + "/projects/{project_id}/triggers", triggerHandler::createTrigger)
                .GET(Constants.V1 + "/triggers/{trigger_id}", triggerHandler::findTrigger)
                .PATCH(Constants.V1 + "/triggers/{trigger_id}", triggerHandler::updateTrigger)
                .DELETE(Constants.V1 + "/triggers/{trigger_id}", triggerHandler::deleteTrigger)
                .GET(Constants.V1 + "/triggers/{trigger_id}/events", triggerHandler::findEvents)
                .POST(Constants.V1 + "/triggers/{trigger_id}/secret", triggerHandler::rotateSecret)
                .POST(Constants.V1 + "/triggers/{trigger_id}/hooks", triggerHandler::hook);
        return routes.build();
    }
}

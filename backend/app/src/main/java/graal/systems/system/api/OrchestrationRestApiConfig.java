// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.system.PlannedJob;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * Le routeur de l'orchestration (2026-10-06 puis 2026-10-10, `complet/orchestration`) : les backfills
 * d'un job ou d'un workflow (créer, lister, lire, annuler) et les tentatives d'étape d'un run de
 * workflow, les déclencheurs sur événement. Opérations additives du contrat. Balayé avec le paquet {@code graal.systems.system.api}
 * par {@link RestApiConfig}, donc sous le même drapeau ({@code graal.system.rest-api.enabled}), comme
 * {@link SocialRestApiConfig}. Le contrat déclare {@code application/json} : aucun prédicat de type de média.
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
        // ADR 0102 (2026-11-03) : décision d'une étape d'approbation, validation d'une définition.
        routes.POST(Constants.V1 + "/workflows/{workflow_id}/runs/{run_id}/steps/{task_name}/decision", workflowStepsHandler::decide)
                .POST(Constants.V1 + "/projects/{project_id}/workflows/validate", workflowStepsHandler::validate)
                .GET(Constants.V1 + "/workflows/{workflow_id}/revisions", workflowStepsHandler::revisions)
                .GET(Constants.V1 + "/workflows/{workflow_id}/revisions/{revision}", workflowStepsHandler::revision);
        // Les déclencheurs sur événement (2026-10-10, F3.11). Le webhook est PUBLIC (GraalSecurityConfig).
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

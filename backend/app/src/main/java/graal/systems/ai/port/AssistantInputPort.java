package graal.systems.ai.port;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/** Les assistants sur la passerelle : code (F6.3), pipeline en langage naturel (F2.6), documentation d'une table (F5.6). */
public interface AssistantInputPort {

    record CodeAssist(String mode, String language, String text, String model, int promptTokens, int completionTokens) {
    }

    /**
     * @param status {@code valid} (vérifié par le moteur), {@code invalid} (refusé même après une correction),
     *               {@code unverified} (moteur injoignable : le DAG est rendu, à vérifier)
     */
    record GeneratedPipeline(Map<String, Object> dag, String status, Map<String, Object> report, String error, String model,
                             int attempts, List<String> history) {
    }

    /** @param status {@code generated} (proposée, non écrite) ou {@code applied} (écrite au catalogue, marquée générée) */
    record TableDescription(String tableId, String table, String description, List<Map<String, Object>> profile, int sampleRows,
                            String sampleError, String model, String status) {
    }

    Mono<CodeAssist> assistCode(Tenant tenant, Map<String, Object> body);

    Mono<GeneratedPipeline> generatePipeline(Tenant tenant, Map<String, Object> body);

    Mono<TableDescription> describeTable(Tenant tenant, Map<String, Object> body);
}

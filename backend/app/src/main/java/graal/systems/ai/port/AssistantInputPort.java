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

/** The assistants on the gateway: code (F6.3), natural-language pipeline (F2.6), documentation of a table (F5.6). */
public interface AssistantInputPort {

    record CodeAssist(String mode, String language, String text, String model, int promptTokens, int completionTokens) {
    }

    /**
     * @param status {@code valid} (verified by the engine), {@code invalid} (refused even after a correction),
     *               {@code unverified} (engine unreachable: the DAG is returned, to be verified)
     */
    record GeneratedPipeline(Map<String, Object> dag, String status, Map<String, Object> report, String error, String model,
                             int attempts, List<String> history) {
    }

    /** @param status {@code generated} (proposed, not written) or {@code applied} (in the catalog, marked generated) */
    record TableDescription(String tableId, String table, String description, List<Map<String, Object>> profile, int sampleRows,
                            String sampleError, String model, String status) {
    }

    Mono<CodeAssist> assistCode(Tenant tenant, Map<String, Object> body);

    Mono<GeneratedPipeline> generatePipeline(Tenant tenant, Map<String, Object> body);

    Mono<TableDescription> describeTable(Tenant tenant, Map<String, Object> body);
}

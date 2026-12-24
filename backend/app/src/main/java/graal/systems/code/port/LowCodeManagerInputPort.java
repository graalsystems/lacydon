package graal.systems.code.port;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeAction;
import graal.systems.code.LowCodeTemplate;
import graal.systems.core.Blob;
import graal.systems.core.Tenant;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

/**
 * Low-code outside the graph (2026-10-06): the template gallery ({@code findTemplates},
 * {@code findTemplateVersions}, {@code findTemplateMetadata}, {@code GenerateTemplate}) and the actions
 * on a DAG ({@code findTasks}, {@code applyTask}). Reading requires {@code /lowcode/read} on the tenant,
 * rendering or applying {@code /lowcode/execute} — checked BEFORE any validation of the input.
 */
public interface LowCodeManagerInputPort {

    /** The LATEST version of each template, by name. */
    Flux<LowCodeTemplate> findTemplates(Tenant tenant);

    /** The versions of a template, from oldest to newest; empty if the template does not exist. */
    Flux<String> findTemplateVersions(Tenant tenant, String name);

    /** A template in a given version; empty if it does not exist. */
    Mono<LowCodeTemplate> findTemplate(Tenant tenant, String name, String version);

    /**
     * The template's DAG, filled with {@code values} (an object {@code {parameter: value}}). Empty if the
     * template does not exist; 400 {@code TEMPLATE_INVALID_VALUES} if a value is missing, is unknown or
     * does not have the declared type.
     */
    Mono<JsonNode> renderTemplate(Tenant tenant, String name, String version, JsonNode values);

    Flux<LowCodeAction> findTaskActions(Tenant tenant);

    /**
     * Applies an action ({@code {"type": "verify"|"code", "language": …, "dag": {…}}}): {@code verify}
     * returns the engine's JSON report, {@code code} the archive of the generated code.
     */
    Mono<Blob> applyTask(Tenant tenant, JsonNode action);
}

package graal.systems.code.api;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.code.LowCodeTemplate;
import graal.systems.code.StandardErrorCodes;
import graal.systems.code.port.LowCodeManagerInputPort;
import graal.systems.core.Blob;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * La galerie de gabarits low-code et les actions sur un DAG (2026-10-06) — les six opérations du contrat
 * qui répondaient 501 par le repli : {@code findTemplates}, {@code findTemplateVersions},
 * {@code findTemplateMetadata}, {@code GenerateTemplate}, {@code findTasks}, {@code applyTask}. Les formes
 * de réponse sont celles du contrat (et du legacy) : liste de {@code {name, latest_version, description}},
 * liste de versions, métadonnée {@code {name, version, description, parameters}}, DAG rendu en 201.
 * Un gabarit inconnu rend 404 {@code TEMPLATE_NOT_FOUND}, comme les autres ressources de graal-api.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class LowCodeHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final LowCodeManagerInputPort lowCodeManagerInputPort;

    public Mono<ServerResponse> findTemplates(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lowCodeManagerInputPort.findTemplates(tenant)
                        .map(LowCodeHandler::summary)
                        .collectList()
                        .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list)));
    }

    public Mono<ServerResponse> findTemplateVersions(ServerRequest request) {
        String name = request.pathVariable("name");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lowCodeManagerInputPort.findTemplateVersions(tenant, name)
                        .collectList()
                        .flatMap(versions -> versions.isEmpty()
                                ? notFound(name, "*")
                                : ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(versions)));
    }

    public Mono<ServerResponse> findTemplateMetadata(ServerRequest request) {
        String name = request.pathVariable("name");
        String version = request.pathVariable("version");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lowCodeManagerInputPort.findTemplate(tenant, name, version)
                        .flatMap(t -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(metadata(t)))
                        .switchIfEmpty(Mono.defer(() -> notFound(name, version))));
    }

    public Mono<ServerResponse> generateTemplate(ServerRequest request) {
        String name = request.pathVariable("name");
        String version = request.pathVariable("version");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(JsonNode.class)
                        .defaultIfEmpty(JsonNodeFactory.instance.missingNode())
                        .flatMap(values -> this.lowCodeManagerInputPort.renderTemplate(tenant, name, version, values))
                        .flatMap(dag -> ServerResponse.status(HttpStatus.CREATED).contentType(MediaType.APPLICATION_JSON).bodyValue(dag))
                        .switchIfEmpty(Mono.defer(() -> notFound(name, version))));
    }

    public Mono<ServerResponse> findTasks(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.lowCodeManagerInputPort.findTaskActions(tenant)
                        .map(a -> Map.of("type", a.type(), "description", a.description()))
                        .collectList()
                        .flatMap(list -> ServerResponse.ok().contentType(MediaType.APPLICATION_JSON).bodyValue(list)));
    }

    public Mono<ServerResponse> applyTask(ServerRequest request) {
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> request.bodyToMono(JsonNode.class)
                        .defaultIfEmpty(JsonNodeFactory.instance.missingNode())
                        .flatMap(action -> this.lowCodeManagerInputPort.applyTask(tenant, action))
                        .flatMap(LowCodeHandler::blob));
    }

    private static Mono<ServerResponse> blob(Blob blob) {
        ServerResponse.BodyBuilder builder = ServerResponse.ok()
                .contentType(MediaType.asMediaType(blob.getMetadata().getContentType()));
        if (blob.getMetadata().getSize() != null && blob.getMetadata().getSize() >= 0) {
            builder = builder.contentLength(blob.getMetadata().getSize());
        }
        if (blob.getMetadata().getFilename() != null) {
            builder = builder.header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + blob.getMetadata().getFilename() + "\"");
        }
        return builder.body(blob.toBytes(), byte[].class);
    }

    private static Map<String, String> summary(LowCodeTemplate t) {
        Map<String, String> summary = new LinkedHashMap<>();
        summary.put("name", t.name());
        summary.put("latest_version", t.version());
        summary.put("description", t.description());
        return summary;
    }

    private static Map<String, Object> metadata(LowCodeTemplate t) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("name", t.name());
        metadata.put("version", t.version());
        metadata.put("description", t.description());
        metadata.put("parameters", t.parameters());
        return metadata;
    }

    private static Mono<ServerResponse> notFound(String name, String version) {
        return ServerResponse.status(HttpStatus.NOT_FOUND)
                .contentType(Constants.DATA_ERROR)
                .bodyValue(StandardErrorCodes.TEMPLATE_NOT_FOUND.getError(name, version));
    }
}

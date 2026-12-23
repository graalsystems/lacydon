package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.core.WorkspaceKeys;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.SessionResult;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.KernelAdapter;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The kernel of a session (ADR 0042 §5): {@code POST http://ws-<sig40>.<infrastructure
 * namespace>.svc:8080/execute} (the same upstream as the workspace relay, {@code
 * platform.workspace.upstream}), with {@code Authorization: token <credential derived from the workspace>} —
 * the user's token never leaves graal-api. The HTTP timeout follows that of the cell, plus a margin.
 */
@Slf4j
@Component
public class KubernetesKernelAdapter implements KernelAdapter {

    static final String TYPE = "kernel";

    private final WorkspaceKeys keys;
    private final NamespaceUtils namespaces;
    private final String upstream;
    private WebClient client;
    private final JsonMapper json = JsonMapper.builder().build();
    /** The namespace of the workspace's infrastructure (2026-10-26); absent (hand-built tests): that of the runs. */
    private RelayNamespaces relayNamespaces;

    @Autowired
    public KubernetesKernelAdapter(WorkspaceKeys keys, NamespaceUtils namespaces,
                                   @Value("${platform.workspace.upstream:http://%s.%s.svc:8080}") String upstream) {
        this.keys = keys;
        this.namespaces = namespaces;
        this.upstream = upstream;
        HttpClient http = HttpClient.create().option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000);
        this.client = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    /**
     * Kernel of a tenant workspace, reached by graal-api: instrumented client (client span,
     * traceparent), like the runs which already receive TRACEPARENT. Optional (hand-built tests).
     */
    @Autowired(required = false)
    public void setObservationRegistry(io.micrometer.observation.ObservationRegistry observationRegistry) {
        this.client = graal.systems.core.metrics.InternalClients.instrument(this.client.mutate(), observationRegistry, "workspace-kernel").build();
    }

    @Autowired(required = false)
    public void setRelayNamespaces(RelayNamespaces relayNamespaces) {
        this.relayNamespaces = relayNamespaces;
    }

    @Override
    public Mono<SessionResult> execute(Tenant tenant, Workspace workspace, String code, int timeoutSeconds) {
        if (!this.keys.enabled()) {
            // Without the workspaces key, no derived credential: 501 like the workspaces themselves.
            return Mono.error(new graal.systems.core.FeatureDisabledException(WorkspaceKeys.FEATURE));
        }
        Mono<String> namespace = this.relayNamespaces == null ? Mono.just(this.namespaces.getRunNamespace(tenant))
                : this.relayNamespaces.of(tenant, workspace.getInfrastructureId());
        return namespace.flatMap(n -> post(workspace, String.format(this.upstream, Utils.workspaceResourceName(workspace.getId()), n),
                code, timeoutSeconds));
    }

    private Mono<SessionResult> post(Workspace workspace, String base, String code, int timeoutSeconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("timeout_seconds", timeoutSeconds);
        return this.client.post()
                .uri(base + "/execute")
                .header("Authorization", "token " + this.keys.toolCredential(TYPE, workspace.getId()))
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .bodyValue(this.json.writeValueAsBytes(body))
                .exchangeToMono(response -> response.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).flatMap(bytes -> {
                    if (response.statusCode().is2xxSuccessful()) {
                        return Mono.just(result(this.json.readTree(bytes)));
                    }
                    if (response.statusCode().value() == 400) {
                        return Mono.error(StandardErrorCodes.SESSION_INVALID.wrapAsException(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)));
                    }
                    log.warn("Kernel of the session (workspace {}): {}", workspace.getId(), response.statusCode().value());
                    return Mono.error(new ServiceUnavailableException("kernel"));
                }))
                .timeout(Duration.ofSeconds(timeoutSeconds + 30L))
                .onErrorMap(e -> !(e instanceof graal.systems.core.InternalException), e -> {
                    log.warn("Kernel of the session (workspace {}) unreachable: {}", workspace.getId(), e.toString());
                    return new ServiceUnavailableException("kernel");
                });
    }

    @SuppressWarnings("unchecked")
    SessionResult result(JsonNode node) {
        SessionResult result = new SessionResult();
        result.setStatus(node.path("status").asString("error"));
        JsonNode count = node.get("execution_count");
        result.setExecutionCount(count == null || count.isNull() ? null : count.asInt());
        result.setDurationMs(node.path("duration_ms").asLong(0));
        result.setOutputs(this.json.convertValue(node.path("outputs"), List.class));
        return result;
    }
}

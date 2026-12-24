package graal.systems.system.yarn;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.BridgeRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * The routes of the YARN bridge (ADR 0054): {@code /yarn/v1/**}, outside the {@code /api/v1} contract (like
 * {@code /iceberg/**}), called only by the {@code yarn-bridge} component on behalf of the Hadoop client. The
 * security chain lets them through ({@code GraalSecurityConfig.PUBLIC_MATCHER}): it is {@link YarnApplications}
 * that checks the bridge token ({@code Authorization: GraalYarn <token>}) and acts under the identity it names.
 * Without a key ({@code graal.yarn.token-key}), they all answer 501 {@code feature_disabled}.
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class YarnBridgeConfig {

    public static final String PREFIX = "/yarn/v1";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Bean
    public YarnBridgeSettings yarnBridgeSettings(
            @Value("${graal.yarn.bridge-address:graal-yarn-bridge:8032}") String address,
            @Value("${graal.yarn.history-port:10020}") int historyPort,
            @Value("${graal.yarn.token-lifetime-seconds:604800}") long lifetime,
            @Value("${graal.runtime.images.yarn-bridge:}") String image,
            @Value("${graal.yarn.application-timeout-seconds:14400}") long timeout,
            @Value("${graal.yarn.nodes-url:http://graal-yarn-bridge:8031}") String nodesUrl,
            @Value("${graal.yarn.scheduler-address:graal-yarn-bridge:8030}") String schedulerAddress,
            @Value("${graal.yarn.max-containers:8}") int maxContainers,
            @Value("${graal.yarn.max-container-memory-mb:4096}") long maxMemory,
            @Value("${graal.yarn.max-container-vcores:2}") int maxVcores,
            @Value("${graal.yarn.default-mode:distributed}") String defaultMode) {
        return new YarnBridgeSettings(address, historyPort, lifetime, image, timeout, nodesUrl, schedulerAddress,
                maxContainers, maxMemory, maxVcores, defaultMode);
    }

    @Bean
    public YarnApplications yarnApplications(@Value("${graal.yarn.token-key:}") String key,
                                             @Value("${graal.yarn.s3-sts-endpoint:}") String stsEndpoint,
                                             @Value("${graal.yarn.s3-session-seconds:43200}") long sessionSeconds,
                                             @Value("${s3.admin.access-id:}") String platformAdminAccessKey,
                                             @Value("${graal.yarn.s3-role-arn:}") String roleArn,
                                             @Value("${graal.storage.sts.region:us-east-1}") String stsRegion,
                                             @Value("${graal.storage.sts.access-key:}") String stsAccessKey,
                                             @Value("${graal.storage.sts.secret-key:}") String stsSecretKey,
                                             YarnBridgeSettings settings,
                                             TenantManagerInputPort tenants, BridgeRepositoryAdapter bridges,
                                             ProjectManagerInputPort projects, JobManagerInputPort jobs,
                                             InstanceTypeManagerInputPort instanceTypes,
                                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.YarnContainerSchedulerAdapter> containers,
                                             org.springframework.beans.factory.ObjectProvider<org.springframework.r2dbc.core.DatabaseClient> db,
                                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.BucketKeysPort> bucketKeys,
                                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.QuotaManagerInputPort> quotas,
                                             org.springframework.beans.factory.ObjectProvider<graal.systems.system.port.YarnContainerReservationPort> reservations) {
        YarnBridgeTokens tokens = null;
        if (StringUtils.isNotBlank(key)) {
            byte[] raw = key.getBytes(StandardCharsets.UTF_8);
            if (raw.length < 32) {
                throw new IllegalStateException("graal.yarn.token-key (GRAAL_YARN_TOKEN_KEY) must be at least 32 bytes long");
            }
            tokens = new YarnBridgeTokens(raw);
        } else {
            log.warn("YARN bridge: no key (GRAAL_YARN_TOKEN_KEY) — no token is issued, /yarn/v1 answers 501");
        }
        YarnApplications apps = new YarnApplications(tokens, settings, tenants, bridges, projects, jobs, instanceTypes,
                containers::getIfAvailable).withBucketKeys(bucketKeys.getIfAvailable())
                .withSessionTokens(new YarnS3SessionTokens(stsEndpoint, sessionSeconds)
                        .withRole(roleArn, stsRegion, stsAccessKey, stsSecretKey))
                .withPlatformAdminAccessKey(platformAdminAccessKey)
                .withQuotas(quotas::getIfAvailable)
                .withReservations(reservations::getIfAvailable);
        org.springframework.r2dbc.core.DatabaseClient client = db.getIfAvailable();
        return client == null ? apps : apps.withStates(new YarnApplicationStates(client));
    }

    @Bean
    public RouterFunction<ServerResponse> yarnBridgeRouterFunction(YarnApplications apps) {
        return RouterFunctions.route()
                .POST(PREFIX + "/applications", r -> r.bodyToMono(byte[].class).defaultIfEmpty(new byte[0])
                        .flatMap(b -> {
                            JsonNode body;
                            try {
                                body = JSON.readTree(b.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : b);
                            } catch (RuntimeException e) {
                                return reply(Mono.error(new YarnApplications.YarnError(400, "invalid JSON body")), 201);
                            }
                            return reply(apps.submit(auth(r), body), 201);
                        }))
                .GET(PREFIX + "/applications", r -> reply(apps.list(auth(r)), 200))
                .GET(PREFIX + "/applications/{id}", r -> reply(apps.report(auth(r), r.pathVariable("id")), 200))
                .POST(PREFIX + "/applications/{id}/kill", r -> reply(apps.kill(auth(r), r.pathVariable("id")), 202))
                .POST(PREFIX + "/applications/{id}/containers", r -> body(r).flatMap(body -> body.isNull()
                        ? reply(Mono.error(new YarnApplications.YarnError(400, "invalid JSON body")), 201)
                        : reply(r.headers().firstHeader(NM_TOKEN) != null
                        ? apps.containersForApplication(r.headers().firstHeader(NM_TOKEN), r.pathVariable("id"), body)
                        : apps.containers(auth(r), r.pathVariable("id"), body), 201)))
                // The state of a distributed application (ADR 0054, phase 2), read and written by the bridge with the
                // application's token: a bridge restart picks up the applications in progress.
                .GET(PREFIX + "/applications/{id}/state", r -> reply(apps.loadState(r.headers().firstHeader(NM_TOKEN),
                        r.pathVariable("id")), 200))
                .PUT(PREFIX + "/applications/{id}/state", r -> body(r).flatMap(body -> body.isNull()
                        ? reply(Mono.error(new YarnApplications.YarnError(400, "invalid JSON body")), 200)
                        : reply(apps.saveState(r.headers().firstHeader(NM_TOKEN), r.pathVariable("id"), body), 200)))
                .build();
    }

    static final String NM_TOKEN = "X-Graal-NM-Token";

    /** The JSON body (empty object if absent); a {@code null} node if it is unreadable. */
    private static Mono<JsonNode> body(ServerRequest r) {
        return r.bodyToMono(byte[].class).defaultIfEmpty(new byte[0]).map(b -> {
            try {
                return JSON.readTree(b.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : b);
            } catch (RuntimeException e) {
                return (JsonNode) JSON.nullNode();
            }
        });
    }

    private static String auth(ServerRequest r) {
        return r.headers().firstHeader(HttpHeaders.AUTHORIZATION);
    }

    private static Mono<ServerResponse> reply(Mono<Map<String, Object>> result, int status) {
        return result.flatMap(body -> ServerResponse.status(status).contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(JSON.writeValueAsString(body)))
                .onErrorResume(YarnApplications.YarnError.class, e -> ServerResponse.status(e.status)
                        .contentType(MediaType.APPLICATION_JSON)
                        .bodyValue(JSON.writeValueAsString(Map.of("message", e.getMessage()))));
    }
}

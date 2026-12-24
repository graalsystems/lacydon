package graal.systems.system.api.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.RbacService;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.TenantManagerInputPort;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * The MLflow proxy ({@link MlflowProxyHandler}), mounted by {@code WorkloadsModule} under the flag
 * {@code graal.system.mlflow-proxy.enabled}. Switched off, {@code /mlflow/**} answers 501
 * ({@code DisabledRoutes}). Mounted but without a server ({@code graal.mlflow.url} empty, the default):
 * 501 {@code feature_disabled: mlflow}.
 *
 * <p>The route is OUTSIDE the {@code /api/v1} contract (like {@code /push} and {@code /docs/**}): its
 * "contract" is MLflow's own REST API, which the {@code mlflow} client speaks. The
 * VirtualServer of {@code deploy/graal} already routes {@code /mlflow} to graal-api.</p>
 *
 * <p>NOT {@code @Configuration}, on purpose: the class is only loaded by the {@code @Import} of
 * {@code WorkloadsModule} (the {@code @Bean} methods are read there in "lite" mode). Annotated, it was
 * picked up by the scan of {@code graal.systems.system.api.RestApiConfig} despite its exclusion
 * filter — the handler tests of {@code system} then mounted the proxy without RBAC and
 * their context no longer started (measured on 2026-10-01, 44 red). The flag, for its part, would
 * no longer cut anything off.</p>
 */
public class MlflowProxyConfig {

    @Bean
    public MlflowProxyHandler mlflowProxyHandler(@Value("${graal.mlflow.url:}") String url,
                                                 TenantManagerInputPort tenants,
                                                 ProjectManagerInputPort projects,
                                                 RbacService rbac,
                                                 org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.RunTokenIssuer> runTokens,
                                                 org.springframework.beans.factory.ObjectProvider<io.micrometer.observation.ObservationRegistry> observationRegistry) {
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                // An artifact is uploaded as a stream: the bound is generous, but it exists.
                .responseTimeout(Duration.ofMinutes(10));
        // INTERNAL MLflow server: instrumented client (client span, traceparent).
        WebClient client = graal.systems.core.metrics.InternalClients.instrument(WebClient.builder(), observationRegistry.getIfAvailable(), "mlflow")
                .clientConnector(new ReactorClientHttpConnector(http))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(MlflowProxyHandler.MAX_JSON_BYTES))
                .build();
        return new MlflowProxyHandler(url, client, tenants, projects, rbac).withRunTokens(runTokens.getIfAvailable());
    }

    @Bean
    public RouterFunction<ServerResponse> mlflowProxyRouterFunction(MlflowProxyHandler handler) {
        return RouterFunctions.route(RequestPredicates.path("/mlflow/{tenant_id}/{project_id}/{*rest}"), handler::handle);
    }

    @Bean
    public MlflowTenantHeaderFilter mlflowTenantHeaderFilter() {
        return new MlflowTenantHeaderFilter();
    }
}

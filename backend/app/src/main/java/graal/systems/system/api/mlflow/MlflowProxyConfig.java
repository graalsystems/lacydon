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
 * Le proxy MLflow ({@link MlflowProxyHandler}), monte par {@code WorkloadsModule} sous le drapeau
 * {@code graal.system.mlflow-proxy.enabled}. Coupe, {@code /mlflow/**} repond 501
 * ({@code DisabledRoutes}). Monte mais sans serveur ({@code graal.mlflow.url} vide, le defaut) :
 * 501 {@code feature_disabled: mlflow}.
 *
 * <p>La route est HORS du contrat {@code /api/v1} (comme {@code /push} et {@code /docs/**}) : son
 * « contrat » est l'API REST de MLflow elle-meme, que le client {@code mlflow} parle. Le
 * VirtualServer de {@code deploy/graal} route deja {@code /mlflow} vers graal-api.</p>
 *
 * <p>PAS {@code @Configuration}, a dessein : la classe n'est chargee que par l'{@code @Import} de
 * {@code WorkloadsModule} (les {@code @Bean} s'y lisent en mode « lite »). Annotee, elle etait
 * ramassee par le balayage de {@code graal.systems.system.api.RestApiConfig} malgre son filtre
 * d'exclusion — les tests de handlers de {@code system} montaient alors le proxy sans RBAC et
 * leur contexte ne demarrait plus (mesure le 2026-10-01, 44 rouges). Le drapeau, lui, ne
 * couperait plus rien.</p>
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
                // Un artefact se televerse en flux : la borne est large, mais elle existe.
                .responseTimeout(Duration.ofMinutes(10));
        // Serveur MLflow INTERNE : client instrumenté (span client, traceparent).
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

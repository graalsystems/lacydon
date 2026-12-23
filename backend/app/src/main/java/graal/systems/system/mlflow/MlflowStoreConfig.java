package graal.systems.system.mlflow;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.ModelRegistryAdapter;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/**
 * MLflow as graal-api's STORE (ADR 0042): the model registry of {@code /api/v1/models} and,
 * when a server is configured, the experiments of {@code /api/v1/projects/{p}/experiments}.
 * Imported by {@code WorkloadsModule} with the proxy, under the same flag
 * ({@code graal.system.mlflow-proxy.enabled}): switched off, the ports it provides answer 501
 * ({@code DisabledModulePorts}). Mounted without a server ({@code graal.mlflow.url} empty): 501
 * {@code feature_disabled: mlflow}, like the proxy.
 *
 * <p>NOT {@code @Configuration}, like {@code MlflowProxyConfig}: loaded by {@code @Import} only.</p>
 */
public class MlflowStoreConfig {

    @Bean
    public MlflowClient mlflowStoreClient(@Value("${graal.mlflow.url:}") String url,
                                          org.springframework.beans.factory.ObjectProvider<io.micrometer.observation.ObservationRegistry> observationRegistry) {
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                // An artifact of a model version is downloaded as a stream: the bound is wide.
                .responseTimeout(Duration.ofMinutes(10));
        // INTERNAL MLflow server: instrumented client (client span, traceparent).
        WebClient client = graal.systems.core.metrics.InternalClients.instrument(WebClient.builder(), observationRegistry.getIfAvailable(), "mlflow")
                .clientConnector(new ReactorClientHttpConnector(http))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
        return new MlflowClient(url, client);
    }

    @Bean
    public MlflowOwnership mlflowOwnership(MlflowClient mlflowStoreClient) {
        return new MlflowOwnership(mlflowStoreClient);
    }

    /**
     * The experiments on MLflow (ADR 0042 §2), INSTEAD of the PostgreSQL store as soon as a server is
     * configured: {@code @Primary}, conditional on a non-empty {@code graal.mlflow.url}. Without a server, the
     * PostgreSQL store ({@code R2dbcExperimentRepositoryAdapterImpl}) remains alone: the experiments
     * API does not depend on an absent component.
     */
    @Bean
    @org.springframework.context.annotation.Primary
    @graal.systems.app.modules.RuntimeCondition(name = "graal.mlflow.url", nonBlank = true)
    public graal.systems.system.adapter.ExperimentRepositoryAdapter mlflowExperimentRepositoryAdapter(MlflowClient mlflowStoreClient) {
        return new MlflowExperimentRepositoryAdapter(mlflowStoreClient);
    }

    @Bean
    public ModelRegistryAdapter mlflowModelRegistryAdapter(MlflowClient mlflowStoreClient, MlflowOwnership mlflowOwnership,
                                                           @Value("${graal.mlflow.models.max-artifact-bytes:8589934592}") long maxBytes,
                                                           @Value("${graal.mlflow.models.max-artifact-files:10000}") int maxFiles) {
        return new MlflowModelRegistryAdapter(mlflowStoreClient, mlflowOwnership, maxBytes, maxFiles);
    }
}

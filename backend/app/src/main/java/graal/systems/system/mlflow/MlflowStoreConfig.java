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
 * MLflow comme MAGASIN de graal-api (ADR 0042) : le registre de modèles de {@code /api/v1/models} et,
 * quand un serveur est configuré, les expériences de {@code /api/v1/projects/{p}/experiments}.
 * Importée par {@code WorkloadsModule} avec le proxy, sous le même drapeau
 * ({@code graal.system.mlflow-proxy.enabled}) : coupé, les ports qu'elle fournit répondent 501
 * ({@code DisabledModulePorts}). Monté sans serveur ({@code graal.mlflow.url} vide) : 501
 * {@code feature_disabled: mlflow}, comme le proxy.
 *
 * <p>PAS {@code @Configuration}, comme {@code MlflowProxyConfig} : chargée par l'{@code @Import} seul.</p>
 */
public class MlflowStoreConfig {

    @Bean
    public MlflowClient mlflowStoreClient(@Value("${graal.mlflow.url:}") String url,
                                          org.springframework.beans.factory.ObjectProvider<io.micrometer.observation.ObservationRegistry> observationRegistry) {
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                // Un artefact d'une version de modèle se télécharge en flux : la borne est large.
                .responseTimeout(Duration.ofMinutes(10));
        // Serveur MLflow INTERNE : client instrumenté (span client, traceparent).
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
     * Les expériences sur MLflow (ADR 0042 §2), À LA PLACE du magasin PostgreSQL dès qu'un serveur est
     * configuré : {@code @Primary}, conditionné à {@code graal.mlflow.url} non vide. Sans serveur, le
     * magasin PostgreSQL ({@code R2dbcExperimentRepositoryAdapterImpl}) reste seul : l'API des
     * expériences ne dépend pas d'un composant absent.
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

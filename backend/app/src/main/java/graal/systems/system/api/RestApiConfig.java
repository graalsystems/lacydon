package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.http.codec.CodecCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.http.MediaType;
import org.springframework.http.codec.HttpMessageReader;
import org.springframework.http.codec.ServerCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.http.codec.multipart.DefaultPartHttpMessageReader;
import org.springframework.http.codec.multipart.MultipartHttpMessageReader;
import org.springframework.http.codec.multipart.Part;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.reactive.config.WebFluxConfigurer;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.result.method.annotation.ArgumentResolverConfigurer;
import org.springframework.web.server.adapter.ForwardedHeaderTransformer;

import static org.springframework.web.reactive.function.server.RequestPredicates.accept;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;

@EnableWebFlux
/**
 * Le perimetre de cette configuration : le paquet {@code graal.systems.system.api}, MOINS les
 * sous-paquets que d'autres modules portent sous leur propre drapeau.
 *
 * <h2>Pourquoi l'exclusion (C7, 2026-09-28)</h2>
 * <p>{@code admin-rest-api}, {@code common-rest-api} et {@code data-rest-api} rangent leurs classes
 * dans {@code graal.systems.system.api.admin}, {@code .common} et {@code .data} : des SOUS-paquets
 * de celui-ci. Dans {@code graal-api}, ou tous les jars sont sur le classpath, ce balayage les
 * ramassait donc aussi, et {@code graal.system.admin-rest-api.enabled=false} (idem common, data) ne
 * coupait rien — mesure par {@code FeatureFlagsContractTest} (« debordement »). Chacun de ces
 * modules a sa configuration, importee par {@code WorkloadsModule} sous son drapeau, qui balaie son
 * propre paquet.</p>
 *
 * <h2>Pourquoi plus d'{@code @Import} de {@code PublicIpServiceManagerConfiguration}</h2>
 * <p>Il avait ete pose au S2 pour les tests de ce module ({@code InfrastructureHandler} injecte un
 * {@code PublicIpServiceManager}). Dans {@code graal-api}, il rendait
 * {@code graal.shared.public-ips.enabled=false} inoperant : la configuration revenait par ici.
 * C'est desormais la {@code TestApplication} de ce module qui l'importe ; dans l'application,
 * {@code PlatformCoreModule} l'importe sous son drapeau, et {@code DisabledAdapters} (module app)
 * repond 501 quand il est coupe.</p>
 */
@Configuration
@ComponentScan(basePackageClasses = RestApiConfig.class,
        excludeFilters = {@ComponentScan.Filter(type = FilterType.REGEX,
                pattern = "graal\\.systems\\.system\\.api\\.(admin|common|data|mlflow|workspace)\\..*"),
                @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class)})
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RestApiConfig implements WebFluxConfigurer {

    /**
     * S1 : {@code JacksonJsonEncoder}/{@code Decoder} de Spring 7 prennent un {@code JsonMapper}
     * (Jackson 3) et non plus un {@code ObjectMapper} (Jackson 2). Le bean auto-configuré par
     * Boot 4 est bien un {@code JsonMapper}.
     */
    private final JsonMapper jsonMapper;

    @Override
    public void configureHttpMessageCodecs(ServerCodecConfigurer configurer) {
        configurer.defaultCodecs().jacksonJsonEncoder(new JacksonJsonEncoder(this.jsonMapper));
        configurer.defaultCodecs().jacksonJsonDecoder(new JacksonJsonDecoder(this.jsonMapper));
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public CodecCustomizer codecCustomizer() {
        return (codecs) -> codecs.defaultCodecs().configureDefaultCodec((codec) -> {
            if (codec instanceof MultipartHttpMessageReader) {
                HttpMessageReader<Part> partReader = ((MultipartHttpMessageReader) codec).getPartReader();
                if (partReader instanceof DefaultPartHttpMessageReader) {
                    ((DefaultPartHttpMessageReader) partReader).setMaxHeadersSize(10 * 1024);
                }
            }
        });
    }

    @Override
    public void configureArgumentResolvers(ArgumentResolverConfigurer configurer) {
        configurer.addCustomResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    /**
     * S2 : bean mutualise. La definition canonique est {{@code graal.systems.app.CoreBeans}},
     * importee avant les modules ; celle-ci ne sert plus que lorsque le module est monte seul
     * (ses propres tests). {{@code @ConditionalOnMissingBean}} est deterministe ici parce que
     * {{@code CoreBeans}} est le PREMIER {{@code @Import}} de {{@code GraalApplication}}.
     */
    public ForwardedHeaderTransformer forwardedHeaderTransformer() {
        return new ForwardedHeaderTransformer();
    }

    /**
     * Les séries d'usage d'un espace de travail et d'un endpoint (ADR 0053, 2026-10-10) : deux
     * opérations ajoutées au contrat, dans un routeur à part pour ne pas allonger celui du dessous.
     */
    @Bean
    public RouterFunction<?> usageMetricsRouterFunction(UsageMetricsHandler usageMetricsHandler) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 -> v1
                        .GET("/workspaces/{workspace_id}/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON),
                                usageMetricsHandler::findWorkspaceMetrics)
                        .GET("/projects/{project_id}/endpoints/{endpoint_id}/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON),
                                usageMetricsHandler::findEndpointMetrics))
                .build();
    }

    /**
     * F7.4 (ADR 0063) : le modèle d'un endpoint pour son init {@code fetch-model}, HORS contrat {@code /api/v1}
     * (comme {@code /mlflow}) ; l'identifiant dérivé de l'endpoint, pas un jeton graal (route publique de la
     * chaîne de sécurité, contrôlée par le handler).
     */
    @Bean
    public RouterFunction<?> servingModelRouterFunction(ServingModelHandler servingModelHandler) {
        return RouterFunctions.route()
                .GET("/serving/{tenant}/{endpoint}/model.zip", servingModelHandler::downloadModel)
                .build();
    }

    @Bean
    /**
     * S2 (CoreBeans, etape 3 de l'ordre anti-casse) : le bean est nomme <strong>systemApiRouterFunction</strong>
     * et non plus {@code apiRouterFunction}. Les huit modules REST declaraient le meme nom ; une
     * fois reunis dans le contexte unique de {@code app}, sept routeurs sur huit auraient disparu
     * — c'est exactement la panne silencieuse que redoute {@code docs/plan-relance.md}. WebFlux
     * compose TOUS les beans {@code RouterFunction} du contexte, il suffit donc qu'ils aient des
     * noms distincts.
     */
    public RouterFunction<?> systemApiRouterFunction(
            JobHandler jobHandler,
            InfrastructureHandler infrastructureHandler,
            EnvHandler envHandler,
            RunHandler runHandler,
            RuntimeHandler runtimeHandler,
            ModelHandler modelHandler,
            SessionHandler sessionHandler,
            LibraryHandler libraryHandler,
            InstanceTypeHandler instanceTypeHandler,
            EventHandler eventHandler,
            SecretHandler secretHandler,
            SecretStoreHandler secretStoreHandler,
            ManagedKdcHandler managedKdcHandler,
            KerberosIdentityHandler kerberosIdentityHandler,
            HistoryHandler historyHandler,
            SearchHandler searchHandler,
            QuotaHandler quotaHandler,
            CapacityHandler capacityHandler,
            ProjectHandler projectHandler,
            WorkflowHandler workflowHandler,
            StyleHandler styleHandler,
            BridgeHandler bridgeHandler,
            DeviceHandler deviceHandler,
            EnrollmentHandler enrollmentHandler,
            StreamHandler streamHandler,
            WorkspaceHandler workspaceHandler,
            GraphHandler graphHandler,
            EndpointHandler endpointHandler,
            DataWarehouseHandler dataWarehouseHandler,
            BucketHandler bucketHandler,
            ExperimentHandler experimenthandler
    ) {
        return RouterFunctions.route()
                .path(Constants.V1, v1 ->
                        v1
                                .GET("/domains/{host}", styleHandler::findTenantByDomain)
                                .GET("/brand/{tenant}/logo", styleHandler::findLogo)
                                .path("/style", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_STYLE), styleHandler::findStyleByTenantId)
                                        .PATCH("", RequestPredicates.accept(Constants.DATA_STYLE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), styleHandler::updateStyle)
                                        .PUT("/logo", RequestPredicates.accept(Constants.DATA_STYLE).and(RequestPredicates.contentType(org.springframework.http.MediaType.IMAGE_PNG, org.springframework.http.MediaType.parseMediaType("image/svg+xml"))), styleHandler::putLogo)
                                        .DELETE("/logo", RequestPredicates.accept(Constants.DATA_STYLE), styleHandler::deleteLogo)
                                )
                                .path("/jobs", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_JOB), jobHandler::findJobs)
                                        .GET("/{job_id}", RequestPredicates.accept(Constants.DATA_JOB), jobHandler::findJobByJobId)
                                        .PATCH("/{job_id}", RequestPredicates.accept(Constants.DATA_JOB).and(RequestPredicates.contentType(Constants.DATA_PATCH)), jobHandler::updateJob)
                                        .DELETE("/{job_id}", jobHandler::deleteJobByJobId)
                                        .GET("/{job_id}/runs", RequestPredicates.accept(Constants.DATA_JOB_RUN), jobHandler::findRunsByJobId)
                                        .POST("/{job_id}/runs", RequestPredicates.accept(Constants.DATA_JOB_RUN).and(RequestPredicates.contentType(Constants.DATA_JOB_RUN)), jobHandler::createRunForJob)
                                        .GET("/{job_id}/runs/{run_id}", RequestPredicates.accept(Constants.DATA_JOB_RUN), jobHandler::findRunByJobIdAndRunId)
                                        .PATCH("/{job_id}/runs/{run_id}", RequestPredicates.accept(Constants.DATA_JOB_RUN).and(RequestPredicates.contentType(Constants.DATA_PATCH)), jobHandler::updateRun)
                                        .GET("/{job_id}/runs/{run_id}/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON), jobHandler::findMetricsByJobIdAndRunId)
                                        .DELETE("/{job_id}/runs/{run_id}", jobHandler::deleteRunByJobIdAndRunId)
                                        .GET("/{job_id}/runs/{run_id}/logs/stream", RequestPredicates.accept(MediaType.TEXT_EVENT_STREAM), jobHandler::streamLogs)
                                        .GET("/{job_id}/runs/{run_id}/logs/download", RequestPredicates.accept(MediaType.TEXT_PLAIN), jobHandler::downloadLogs)
                                        .GET("/{job_id}/runs/{run_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), jobHandler::getLogs)
                                        .GET("/{job_id}/runs/{run_id}/events", RequestPredicates.accept(Constants.DATA_EVENT), eventHandler::findRunEventsByRunId)
                                        .POST("/{job_id}/runs/{run_id}/events", RequestPredicates.accept(Constants.DATA_EVENT).and(RequestPredicates.contentType(Constants.DATA_EVENT)), eventHandler::createRunEventForRunId)
                                        .GET("/{job_id}/runs/{run_id}/report", accept(MediaType.APPLICATION_JSON), jobHandler::getRunReport)
                                        .GET("/{job_id}/runs/{run_id}/measures", accept(MediaType.APPLICATION_JSON), jobHandler::getRunMeasures)
                                        .GET("/{job_id}/measures", accept(MediaType.APPLICATION_JSON), jobHandler::getJobMeasureNames)
                                        .GET("/{job_id}/measures/{name}", accept(MediaType.APPLICATION_JSON), jobHandler::getJobMeasureSeries)
                                        .GET("/{job_id}/runs/{run_id}/files", accept(MediaType.APPLICATION_JSON), jobHandler::getFiles)
                                        .GET("/{job_id}/runs/{run_id}/files/{filename}", accept(MediaType.ALL), jobHandler::getFile)
                                        .GET("/{job_id}/stats", RequestPredicates.accept(Constants.DATA_RUNSTATS), jobHandler::findStatsByJobId)
                                        .GET("/{job_id}/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON), jobHandler::findMetricsByJobId)
                                        .GET("/{job_id}/notification-deliveries", RequestPredicates.accept(MediaType.APPLICATION_JSON), jobHandler::findNotificationDeliveries)
                                )
                                .path("/infrastructures", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_INFRASTRUCTURE), infrastructureHandler::findInfrastructures)
                                        .GET("/{infrastructure_id}", RequestPredicates.accept(Constants.DATA_INFRASTRUCTURE), infrastructureHandler::findInfrastructureById)
                                        .DELETE("/{infrastructure_id}", infrastructureHandler::deleteInfrastructureById)
                                        .GET("/{infrastructure_id}/public-ips", RequestPredicates.accept(MediaType.APPLICATION_JSON), infrastructureHandler::findPublicIpsByInfrastructureId)
                                        .GET("/{infrastructure_id}/services", RequestPredicates.accept(Constants.DATA_SERVICES), infrastructureHandler::findServicesByInfrastructureId)
                                        .PATCH("/{infrastructure_id}", RequestPredicates.accept(Constants.DATA_INFRASTRUCTURE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), infrastructureHandler::updateInfrastructure)
                                        .POST("", RequestPredicates.accept(Constants.DATA_INFRASTRUCTURE), infrastructureHandler::createInfrastructure)
                                        .GET("/{infrastructure_id}/capacity", RequestPredicates.accept(Constants.DATA_CAPACITY), infrastructureHandler::findCapacityByInfrastructureById)
                                        .POST("/{infrastructure_id}/check", RequestPredicates.accept(MediaType.APPLICATION_JSON), infrastructureHandler::checkInfrastructure)
                                )
                                .path("/workflows", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_WORKFLOW), workflowHandler::findWorkflows)
                                        .GET("/{workflow_id}", RequestPredicates.accept(Constants.DATA_WORKFLOW), workflowHandler::findWorkflowById)
                                        .PATCH("/{workflow_id}", RequestPredicates.accept(Constants.DATA_WORKFLOW).and(RequestPredicates.contentType(Constants.DATA_PATCH)), workflowHandler::updateWorkflow)
                                        .DELETE("/{workflow_id}", workflowHandler::deleteWorkflowById)
                                        .GET("/{workflow_id}/runs", RequestPredicates.accept(Constants.DATA_WORKFLOW_RUN), workflowHandler::findRunsByWorkflowId)
                                        .POST("/{workflow_id}/runs", RequestPredicates.accept(Constants.DATA_WORKFLOW_RUN).and(RequestPredicates.contentType(Constants.DATA_WORKFLOW_RUN)), workflowHandler::createRunForWorkflow)
                                        .GET("/{workflow_id}/runs/{run_id}", RequestPredicates.accept(Constants.DATA_WORKFLOW_RUN), workflowHandler::findRunByWorkflowIdAndRunId)
                                        .DELETE("/{workflow_id}/runs/{run_id}", workflowHandler::deleteRunByWorkflowIdAndRunId)
                                        // Le contrat déclarait `jobrun+json` seul : `cancel_workflow_run` (MCP) l'envoyait et recevait 501 du repli.
                                        .PATCH("/{workflow_id}/runs/{run_id}", RequestPredicates.accept(Constants.DATA_WORKFLOW_RUN, Constants.DATA_JOB_RUN).and(RequestPredicates.contentType(Constants.DATA_PATCH)), workflowHandler::updateRun)
                                        .POST("/{workflow_id}/runs/{run_id}/rerun", RequestPredicates.accept(Constants.DATA_WORKFLOW_RUN), workflowHandler::rerunWorkflowRun)
                                        .GET("/{workflow_id}/runs/{run_id}/events", RequestPredicates.accept(Constants.DATA_EVENT), eventHandler::findWorkflowRunEventsByRunId)
                                        .POST("/{workflow_id}/runs/{run_id}/events", RequestPredicates.accept(Constants.DATA_EVENT).and(RequestPredicates.contentType(Constants.DATA_EVENT)), eventHandler::createWorkflowRunEventForRunId)
                                        .GET("/{workflow_id}/stats", RequestPredicates.accept(Constants.DATA_RUNSTATS), workflowHandler::findStatsByWorkflowId)
                                )
                                .path("/secrets", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_SECRET), secretHandler::findSecrets)
                                        .GET("/{secret_id}", r -> r.queryParams().containsKey("data"), secretHandler::findSecretById)
                                        .GET("/{secret_id}", RequestPredicates.accept(Constants.DATA_SECRET), secretHandler::findSecretById)
                                        .PATCH("/{secret_id}", RequestPredicates.accept(Constants.DATA_SECRET).and(RequestPredicates.contentType(Constants.DATA_PATCH)), secretHandler::updateSecret)
                                        .POST("", RequestPredicates.accept(Constants.DATA_SECRET).and(RequestPredicates.contentType(Constants.DATA_SECRET)), secretHandler::createSecret)
                                        .DELETE("/{secret_id}", secretHandler::deleteSecretById)
                                )
                                // ADR 0095 (2026-10-27) : le coffre externe des secrets du locataire.
                                .path("/secret-store", api -> api
                                        .GET("", secretStoreHandler::find)
                                        .PUT("", secretStoreHandler::update)
                                        .DELETE("", secretStoreHandler::delete)
                                        .POST("/check", secretStoreHandler::check)
                                        .POST("/migrate", secretStoreHandler::migrate)
                                )
                                // Lot KG1 (2026-11-08) : le KDC Kerberos géré du locataire.
                                .path("/kerberos/kdc", api -> api
                                        .GET("", managedKdcHandler::find)
                                        .POST("", managedKdcHandler::create)
                                        .DELETE("", managedKdcHandler::delete)
                                        // Lot KG2b (2026-11-09) : l'interrupteur sso_users et les routes de l'utilisateur.
                                        .PATCH("", managedKdcHandler::update)
                                        .GET("/me/client-config", managedKdcHandler::clientConfig)
                                        .POST("/me/certificate", managedKdcHandler::certificate)
                                        .GET("/principals", managedKdcHandler::findPrincipals)
                                        .POST("/principals", managedKdcHandler::createPrincipal)
                                        .DELETE("/principals/{principalId}", managedKdcHandler::deletePrincipal)
                                        .POST("/principals/{principalId}/rotate", managedKdcHandler::rotatePrincipal)
                                        .GET("/principals/{principalId}/keytab", managedKdcHandler::keytab)
                                        // Lot KG2c (2026-11-09) : rétablir un utilisateur révoqué.
                                        .POST("/principals/{principalId}/restore", managedKdcHandler::restorePrincipal)
                                        // Lot KG3 (2026-11-09) : les confiances inter-realms (l'AD du client vers le KDC géré).
                                        .GET("/trusts", managedKdcHandler::findTrusts)
                                        .POST("/trusts", managedKdcHandler::createTrust)
                                        .DELETE("/trusts/{trustId}", managedKdcHandler::deleteTrust)
                                        .POST("/trusts/{trustId}/rotate", managedKdcHandler::rotateTrust)
                                )
                                // ADR 0114, lot K2 (2026-11-25) : les realms Kerberos du locataire et les identités Kerberos
                                // d'un projet (KerberosIdentityManager, PR des ressources). Sans prédicat d'Accept ni de
                                // Content-Type, comme les connexions : la console envoie application/json.
                                .path("/kerberos/realms", api -> api
                                        .GET("", kerberosIdentityHandler::findRealms)
                                        .POST("", kerberosIdentityHandler::createRealm)
                                        .GET("/{realm_id}", kerberosIdentityHandler::findRealmById)
                                        .PATCH("/{realm_id}", kerberosIdentityHandler::updateRealm)
                                        .DELETE("/{realm_id}", kerberosIdentityHandler::deleteRealm)
                                )
                                .path("/projects/{project_id}/kerberos-identities", api -> api
                                        .GET("", kerberosIdentityHandler::findIdentities)
                                        .POST("", kerberosIdentityHandler::createIdentity)
                                        .GET("/{identity_id}", kerberosIdentityHandler::findIdentityById)
                                        .PATCH("/{identity_id}", kerberosIdentityHandler::updateIdentity)
                                        .DELETE("/{identity_id}", kerberosIdentityHandler::deleteIdentity)
                                )
                                // Lot KG2c (2026-11-09) : le relais HTTPS KKDCP, ANONYME (GraalSecurityConfig.KDC_PROXY).
                                // Sans prédicat de type : un Content-Type faux reçoit 415 du handler, pas le 501 du repli.
                                .POST("/kerberos/kdcproxy/{proxyId}", managedKdcHandler::kdcProxy)
                                .path("/runs", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_RUN_WITH_JOB), runHandler::findLatestRuns)
                                )
                                .path("/env", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_ENV), envHandler::getEnv)
                                        .GET("/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON), envHandler::findMetrics)
                                        .GET("/endpoints", RequestPredicates.accept(MediaType.APPLICATION_JSON), envHandler::getEndpoints)
                                )
                                .path("/capacity", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_CAPACITY), capacityHandler::getCapacity)
                                )
                                .path("/runtimes", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_RUNTIME), runtimeHandler::findRuntimes)
                                        .GET("/{runtime_id}", RequestPredicates.accept(Constants.DATA_RUNTIME), runtimeHandler::findRuntimeById)
                                        .DELETE("/{runtime_id}", runtimeHandler::deleteRuntimeById)
                                        .PATCH("/{runtime_id}", RequestPredicates.accept(Constants.DATA_RUNTIME).and(RequestPredicates.contentType(Constants.DATA_PATCH)), runtimeHandler::updateRuntime)
                                        .GET("/{runtime_id}/versions", RequestPredicates.accept(Constants.DATA_RUNTIMEVERSION), runtimeHandler::findVersionsByRuntimeId)
                                        .POST("/{runtime_id}/versions", RequestPredicates.accept(Constants.DATA_RUNTIMEVERSION).and(RequestPredicates.contentType(Constants.DATA_RUNTIMEVERSION)), runtimeHandler::createVersionForRuntime)
                                        .GET("/{runtime_id}/versions/{version_id}", RequestPredicates.accept(Constants.DATA_RUNTIMEVERSION), runtimeHandler::findVersionByRuntimeIdAndRuntimeVersionId)
                                        .DELETE("/{runtime_id}/versions/{version_id}", runtimeHandler::deleteVersionForRuntimeById)
                                        .PATCH("/{runtime_id}/versions/{version_id}", RequestPredicates.accept(Constants.DATA_RUNTIMEVERSION).and(RequestPredicates.contentType(Constants.DATA_PATCH)), runtimeHandler::updateVersionForRuntime)
                                        .GET("/{runtime_id}/versions/{version_id}/dependencies", RequestPredicates.accept(Constants.DATA_DEPENDENCIES), runtimeHandler::findDependenciesByRuntimeIdAndRuntimeVersionId)
                                        .PATCH("/{runtime_id}/builds", RequestPredicates.accept(Constants.DATA_BUILD), runtimeHandler::buildRuntime)
                                        .GET("/{runtime_id}/builds", RequestPredicates.accept(Constants.DATA_BUILD), runtimeHandler::findBuildsForRuntime)
                                        .GET("/{runtime_id}/builds/{build_id}", RequestPredicates.accept(Constants.DATA_BUILD), runtimeHandler::findBuildByRuntimeIdAndBuildId)
                                        .GET("/{runtime_id}/builds/{build_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), runtimeHandler::getLogs)
                                        .POST("", RequestPredicates.accept(Constants.DATA_RUNTIME).and(RequestPredicates.contentType(Constants.DATA_RUNTIME)), runtimeHandler::createRuntime)
                                )
                                .path("/libraries", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_BLOBMETADATA), libraryHandler::findLibraries)
                                        .POST("", RequestPredicates.contentType(MediaType.MULTIPART_FORM_DATA).and(RequestPredicates.accept(Constants.DATA_BLOBMETADATA)), libraryHandler::uploadLibrary)
                                        .GET("/{library_id}", accept(Constants.DATA_BLOBMETADATA).and(r -> r.queryParams().containsKey("metadata")), libraryHandler::findMetadata)
                                        .GET("/{library_id}", libraryHandler::downloadLibrary)
                                        .DELETE("/{library_id}", libraryHandler::deleteLibraryById)
                                )
                                .path("/instance-types", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_INSTANCE_TYPE), instanceTypeHandler::findInstanceTypes)
                                        .GET("/{instance_type_id}", accept(Constants.DATA_INSTANCE_TYPE), instanceTypeHandler::findInstanceTypeById)
                                        .POST("", RequestPredicates.accept(Constants.DATA_INSTANCE_TYPE).and(RequestPredicates.contentType(Constants.DATA_INSTANCE_TYPE)), instanceTypeHandler::createInstanceType)
                                        .DELETE("/{instance_type_id}", instanceTypeHandler::deleteInstanceTypeById)
                                )
                                .path("/search", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_RESULT), searchHandler::findSearchDocumentsByInput)
                                        .GET("/history", RequestPredicates.accept(Constants.DATA_SEARCH_HISTORY), historyHandler::getSearchHistory)
                                        .POST("/history", RequestPredicates.accept(Constants.DATA_SEARCH_HISTORY).and(RequestPredicates.contentType(Constants.DATA_SEARCH_HISTORY)), historyHandler::addSearchHistoryForUser)
                                )
                                .path("/history", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_RESULT), historyHandler::getResourceHistory)
                                        .POST("", historyHandler::addResourceHistoryForUser)
                                )
                                .path("/quotas", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_QUOTA), quotaHandler::findQuotas)
                                        .GET("/{quota_id}", RequestPredicates.accept(Constants.DATA_QUOTA), quotaHandler::findQuotaById)
                                        // `/bykey/{id}` retiré le 2026-10-03 (dette 52) : doublon hors contrat de `/{quota_id}`, même handler.
                                        // Ni POST ni DELETE : hors contrat, et ils ne vérifiaient AUCUN droit — tout
                                        // utilisateur du locataire relevait son propre quota (retirés le 2026-10-02).
                                )
                                // D6 (2026-10-27) : le plafond d'UN locataire, réglé par l'administrateur de la PLATEFORME
                                // seul (QuotaManager#platformOnly : 403 pour tout autre, l'admin du locataire compris).
                                .path("/tenants/{tenant_id}/quotas", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_QUOTA), quotaHandler::findTenantQuotas)
                                        .PUT("/{key}", RequestPredicates.accept(Constants.DATA_QUOTA).and(RequestPredicates.contentType(Constants.DATA_QUOTA)), quotaHandler::setTenantQuota)
                                        .DELETE("/{key}", quotaHandler::deleteTenantQuota)
                                )
                                .path("/bridges", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_BRIDGE), bridgeHandler::findBridges)
                                        .GET("/{bridge_id}", RequestPredicates.accept(Constants.DATA_BRIDGE), bridgeHandler::findBridgeById)
                                        .PATCH("/{bridge_id}", RequestPredicates.accept(Constants.DATA_BRIDGE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), bridgeHandler::updateBridge)
                                        .POST("", RequestPredicates.accept(Constants.DATA_BRIDGE).and(RequestPredicates.contentType(Constants.DATA_BRIDGE)), bridgeHandler::createBridge)
                                        .DELETE("/{bridge_id}", bridgeHandler::deleteBridgeById)
                                )
                                .path("/devices", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_DEVICE), deviceHandler::findDevices)
                                        .GET("/{device_id}", RequestPredicates.accept(Constants.DATA_DEVICE), deviceHandler::findDeviceById)
                                        .PATCH("/{device_id}", RequestPredicates.accept(Constants.DATA_DEVICE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), deviceHandler::updateDevice)
                                        .POST("", RequestPredicates.contentType(MediaType.MULTIPART_FORM_DATA).and(RequestPredicates.accept(Constants.DATA_DEVICE)), deviceHandler::createDevice)
                                        .DELETE("/{device_id}", deviceHandler::deleteDeviceById)
                                )
                                .path("/enrollments", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_ENROLLMENT), enrollmentHandler::findEnrollments)
                                        .GET("/{enrollment_id}", RequestPredicates.accept(Constants.DATA_ENROLLMENT), enrollmentHandler::findEnrollmentById)
                                        .POST("", RequestPredicates.accept(Constants.DATA_ENROLLMENT).and(RequestPredicates.contentType(Constants.DATA_ENROLLMENT)), enrollmentHandler::createEnrollment)
                                        .DELETE("/{enrollment_id}", enrollmentHandler::deleteEnrollmentById)
                                )
                                .path("/workspaces", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_WORKSPACE), workspaceHandler::findWorkspaces)
                                        .GET("/{workspace_id}", RequestPredicates.accept(Constants.DATA_WORKSPACE), workspaceHandler::findWorkspaceById)
                                        .GET("/{workspace_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), workspaceHandler::getLogs)
                                        .PATCH("/{workspace_id}", RequestPredicates.accept(Constants.DATA_WORKSPACE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), workspaceHandler::updateWorkspace)
                                        .POST("/{workspace_id}/files", RequestPredicates.accept(MediaType.MULTIPART_FORM_DATA), workspaceHandler::uploadFile)
                                        // Dette 58 : démarrer et arrêter un espace (KubernetesWorkspaceSchedulerAdapter.start/stop).
                                        .POST("/{workspace_id}/start", workspaceHandler::startWorkspace)
                                        .POST("/{workspace_id}/stop", workspaceHandler::stopWorkspace)
                                        .POST("", RequestPredicates.accept(Constants.DATA_WORKSPACE).and(RequestPredicates.contentType(Constants.DATA_WORKSPACE)), workspaceHandler::createWorkspace)
                                        .DELETE("/{workspace_id}", workspaceHandler::deleteWorkspaceById)
                                )
                                .path("/graphs", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_GRAPH), graphHandler::findGraphs)
                                        .GET("/{graph_id}", RequestPredicates.accept(Constants.DATA_GRAPH), graphHandler::findGraphById)
                                        .PATCH("/{graph_id}", RequestPredicates.accept(Constants.DATA_GRAPH).and(RequestPredicates.contentType(Constants.DATA_PATCH)), graphHandler::updateGraph)
                                        .POST("", RequestPredicates.accept(Constants.DATA_GRAPH).and(RequestPredicates.contentType(Constants.DATA_GRAPH)), graphHandler::createGraph)
                                        .DELETE("/{graph_id}", graphHandler::deleteGraphById)
                                )
                                .path("/datawarehouses", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_DATAWAREHOUSE), dataWarehouseHandler::findDataWarehouses)
                                        .GET("/{datawarehouse_id}", RequestPredicates.accept(Constants.DATA_DATAWAREHOUSE), dataWarehouseHandler::findDataWarehouseById)
                                        .GET("/{datawarehouse_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), dataWarehouseHandler::getLogs)
                                        .PATCH("/{datawarehouse_id}", RequestPredicates.accept(Constants.DATA_DATAWAREHOUSE).and(RequestPredicates.contentType(Constants.DATA_PATCH)), dataWarehouseHandler::updateDataWarehouse)
                                        .POST("", RequestPredicates.accept(Constants.DATA_DATAWAREHOUSE).and(RequestPredicates.contentType(Constants.DATA_DATAWAREHOUSE)), dataWarehouseHandler::createDataWarehouse)
                                        .DELETE("/{datawarehouse_id}", dataWarehouseHandler::deleteDataWarehouseById)
                                        .POST("/{datawarehouse_id}/start", dataWarehouseHandler::startDataWarehouse)
                                        .POST("/{datawarehouse_id}/stop", dataWarehouseHandler::stopDataWarehouse)
                                        .POST("/{datawarehouse_id}/rotate", dataWarehouseHandler::rotateDataWarehouse)
                                        .POST("/{datawarehouse_id}/promote", dataWarehouseHandler::promoteDataWarehouse)
                                        .POST("/{datawarehouse_id}/upgrade", dataWarehouseHandler::upgradeDataWarehouse)
                                        .path("/{datawarehouse_id}/changes", changes -> changes
                                                .GET("", RequestPredicates.accept(Constants.DATA_CHANGE), dataWarehouseHandler::findChanges)
                                                .POST("", RequestPredicates.accept(MediaType.MULTIPART_FORM_DATA), dataWarehouseHandler::addChanges)
                                        )
                                        .POST("/{datawarehouse_id}/queries", RequestPredicates.contentType(Constants.DATA_QUERY, MediaType.APPLICATION_JSON), dataWarehouseHandler::queryDataWarehouse)
                                        .path("/{datawarehouse_id}/tables", tables -> tables
                                                .GET("", RequestPredicates.accept(Constants.DATA_TABLE), dataWarehouseHandler::findTables)
                                        )
                                )
                                .path("/projects", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_PROJECT), projectHandler::findProjects)
                                        .GET("/{project_id}", RequestPredicates.accept(Constants.DATA_PROJECT), projectHandler::findProjectById)
                                        .PATCH("/{project_id}", RequestPredicates.accept(Constants.DATA_PROJECT).and(RequestPredicates.contentType(Constants.DATA_PATCH)), projectHandler::updateProject)
                                        .POST("", RequestPredicates.accept(Constants.DATA_PROJECT).and(RequestPredicates.contentType(Constants.DATA_PROJECT)), projectHandler::createProject)
                                        .DELETE("/{project_id}", projectHandler::deleteProjectById)
                                        .GET("/{project_id}/stats", RequestPredicates.accept(Constants.DATA_RUNSTATS), projectHandler::findStatsByProjectId)
                                        .GET("/{project_id}/metrics", RequestPredicates.accept(MediaType.APPLICATION_JSON), projectHandler::findMetricsByProjectId)
                                        .GET("/{project_id}/jobs", RequestPredicates.accept(Constants.DATA_JOB), projectHandler::findJobsByProjectId)
                                        .POST("/{project_id}/jobs", RequestPredicates.accept(Constants.DATA_JOB).and(RequestPredicates.contentType(Constants.DATA_JOB)), projectHandler::createJob)
                                        .GET("/{project_id}/workflows", RequestPredicates.accept(Constants.DATA_WORKFLOW), projectHandler::findWorkflowsByProjectId)
                                        .POST("/{project_id}/workflows", RequestPredicates.accept(Constants.DATA_WORKFLOW).and(RequestPredicates.contentType(Constants.DATA_WORKFLOW)), projectHandler::createWorkflow)
                                        .GET("/{project_id}/runs", RequestPredicates.accept(Constants.DATA_RUN_WITH_JOB), projectHandler::findLatestRunsByProjectId)
                                        .GET("/{project_id}/banner", projectHandler::findBannerByProjectId)
                                        .POST("/{project_id}/banner", projectHandler::updateBannerByProjectId)
                                        .path("/{project_id}/endpoints", endpoints -> endpoints
                                                .GET("", RequestPredicates.accept(Constants.DATA_ENDPOINT), endpointHandler::findEndpoints)
                                                .GET("/{endpoint_id}", RequestPredicates.accept(Constants.DATA_ENDPOINT), endpointHandler::findEndpointById)
                                                .GET("/{endpoint_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), endpointHandler::getLogs)
                                                .GET("/{endpoint_id}/proxy/metadata", endpointHandler::callProxyMetadata)
                                                .POST("/{endpoint_id}/proxy/infer", endpointHandler::callProxyInfer)
                                                .PATCH("/{endpoint_id}", RequestPredicates.accept(Constants.DATA_ENDPOINT).and(RequestPredicates.contentType(Constants.DATA_PATCH)), endpointHandler::updateEndpoint)
                                                .POST("", RequestPredicates.accept(Constants.DATA_ENDPOINT).and(RequestPredicates.contentType(Constants.DATA_ENDPOINT)), endpointHandler::createEndpoint)
                                                .DELETE("/{endpoint_id}", endpointHandler::deleteEndpointById)
                                        )
                                        .path("/{project_id}/experiments", experiments -> experiments
                                                .GET("", RequestPredicates.accept(Constants.DATA_EXPERIMENT), experimenthandler::findExperiments)
                                                .POST("", RequestPredicates.accept(Constants.DATA_EXPERIMENT).and(RequestPredicates.contentType(Constants.DATA_EXPERIMENT)), experimenthandler::createExperiment)
                                                .GET("/{experiment_id}", RequestPredicates.accept(Constants.DATA_EXPERIMENT), experimenthandler::findExperimentById)
                                                .DELETE("/{experiment_id}", experimenthandler::deleteExperimentById)
                                                .PATCH("/{experiment_id}", RequestPredicates.accept(Constants.DATA_EXPERIMENT).and(RequestPredicates.contentType(Constants.DATA_PATCH)), experimenthandler::updateExperiment)
                                                .GET("/{experiment_id}/metrics", experimenthandler::getExperimentMetrics)
                                                .path("{experiment_id}/runs", runs -> runs
                                                        .GET("", RequestPredicates.accept(Constants.DATA_EXPERIMENTRUN), experimenthandler::findRunsForExperiment)
                                                        .POST("", RequestPredicates.accept(Constants.DATA_EXPERIMENTRUN).and(RequestPredicates.contentType(Constants.DATA_EXPERIMENTRUN)), experimenthandler::createRunForExperiment)
                                                        .GET("/{run_id}", RequestPredicates.accept(Constants.DATA_EXPERIMENTRUN), experimenthandler::findExperimentRunById)
                                                        .DELETE("/{run_id}", experimenthandler::deleteExperimentRunById)
                                                        .PATCH("/{run_id}", RequestPredicates.accept(Constants.DATA_EXPERIMENTRUN).and(RequestPredicates.contentType(Constants.DATA_PATCH)), experimenthandler::updateExperimentRun)
                                                        .GET("/{run_id}/metrics", experimenthandler::getExperimentRunMetrics)
                                                        .POST("/{run_id}/metrics", r -> r.queryParams().containsKey("key") && r.queryParams().containsKey("value") && r.queryParams().containsKey("step") && r.queryParams().containsKey("timestamp"), experimenthandler::logExperimentRunMetric)
                                                        .GET("/{run_id}/params", experimenthandler::getExperimentRunParams)
                                                        .POST("/{run_id}/params", r -> r.queryParams().containsKey("key") && r.queryParams().containsKey("value"), experimenthandler::logExperimentRunParam)
                                                )
                                        )
                                )
                                .path("/buckets", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_BUCKET), bucketHandler::findBuckets)
                                        .GET("/{bucket_id}", RequestPredicates.accept(Constants.DATA_BUCKET), bucketHandler::findBucketById)
                                        .PATCH("/{bucket_id}", RequestPredicates.accept(Constants.DATA_BUCKET).and(RequestPredicates.contentType(Constants.DATA_PATCH)), bucketHandler::updateBucket)
                                        .POST("", RequestPredicates.accept(Constants.DATA_BUCKET).and(RequestPredicates.contentType(Constants.DATA_BUCKET)), bucketHandler::createBucket)
                                        .DELETE("/{bucket_id}", bucketHandler::deleteBucketById)
                                        .path("/{bucket_id}/data", data -> data
                                                .GET("", RequestPredicates.accept(Constants.DATA_FILE), bucketHandler::getChildren)
                                                .POST("", RequestPredicates.accept(MediaType.MULTIPART_FORM_DATA), bucketHandler::uploadFile)
                                                .GET("", r -> r.queryParams().containsKey("download") && r.queryParams().containsKey("path")
                                                        , bucketHandler::downloadFile)
                                                .DELETE("", r -> r.queryParams().containsKey("path"), bucketHandler::deleteFile)
                                        )
                                )
                                .path("/streams", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_STREAM), streamHandler::findStreams)
                                        .GET("/{stream_id}", RequestPredicates.accept(Constants.DATA_STREAM), streamHandler::findStreamById)
                                        .GET("/{stream_id}/logs", RequestPredicates.accept(Constants.DATA_LOG), streamHandler::getLogs)
                                        .POST("/{stream_id}/inspect", streamHandler::inspectStream)
                                        .PATCH("/{stream_id}", RequestPredicates.accept(Constants.DATA_STREAM).and(RequestPredicates.contentType(Constants.DATA_PATCH)), streamHandler::updateStream)
                                        .POST("", RequestPredicates.accept(Constants.DATA_STREAM).and(RequestPredicates.contentType(Constants.DATA_STREAM)), streamHandler::createStream)
                                        .DELETE("/{stream_id}", streamHandler::deleteStreamById)
                                )
                                // Sessions interactives (ADR 0042 §5) : un noyau Jupyter par session, porté par un
                                // espace de travail `kernel` ; contrat legacy FastAPI (application/json).
                                .path("/sessions", api -> api
                                        .GET("", sessionHandler::findSessions)
                                        .POST("", sessionHandler::createSession)
                                        .GET("/{session_id}", sessionHandler::findSession)
                                        .POST("/{session_id}", sessionHandler::runSession)
                                        .DELETE("/{session_id}", sessionHandler::deleteSession)
                                )
                                .path("/models", api -> api
                                        .GET("", RequestPredicates.accept(Constants.DATA_MODEL), modelHandler::findModels)
                                        .POST("", RequestPredicates.accept(Constants.DATA_MODEL).and(RequestPredicates.contentType(Constants.DATA_MODEL)), modelHandler::createModel)
                                        .GET("/{model_id}", RequestPredicates.accept(Constants.DATA_MODEL), modelHandler::findModelById)
                                        .PATCH("/{model_id}", RequestPredicates.accept(Constants.DATA_MODEL).and(RequestPredicates.contentType(Constants.DATA_PATCH)), modelHandler::updateModel)
                                        .DELETE("/{model_id}", modelHandler::deleteModelById)
                                        .GET("/{model_id}/versions", RequestPredicates.accept(Constants.DATA_MODELVERSION), modelHandler::findVersionsByModelId)
                                        .POST("/{model_id}/versions", RequestPredicates.accept(Constants.DATA_MODELVERSION).and(RequestPredicates.contentType(Constants.DATA_MODELVERSION)), modelHandler::createModelVersion)
                                        .PATCH("/{model_id}/versions/{version_id}", RequestPredicates.accept(Constants.DATA_MODELVERSION).and(RequestPredicates.contentType(Constants.DATA_PATCH)), modelHandler::updateModelVersion)
                                        .GET("/{model_id}/versions/{version_id}", modelHandler::downloadVersionByModelId)
                                        // Registre de modèles sur MLflow (ADR 0042). Le dépôt d'artefacts hors contrat
                                        // (POST /{model_id}/versions/{version_id}) n'existe plus : une version naît d'une
                                        // source du projet (run, artefact servi, modèle journalisé).
                                        .GET("/{model_id}/versions/{version_id}/metadata", accept(Constants.DATA_BLOBMETADATA), modelHandler::findMetadata)
                                        .DELETE("/{model_id}/versions/{version_id}", modelHandler::deleteVersionByModelId)
                                )
                )
                .build();
    }
}

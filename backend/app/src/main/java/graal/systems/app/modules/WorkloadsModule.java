package graal.systems.app.modules;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * <strong>workloads</strong> module — projects, jobs, runs, workflows, secrets, libraries, runtimes, Kubernetes
 * scheduler, S3 storage, low-code editor.
 *
 * <p>Step 2 of the anti-breakage order of the plan: configurations are no longer discovered by
 * auto-configuration, they are <strong>imported explicitly</strong>, one by one. The list
 * below IS the flag table: one line = one configuration = one
 * {@code graal.<service>.<module>.enabled} property. Setting the property to {@code false} removes the
 * configuration from the context. The contract stays stable: a route whose adapter is absent
 * answers <strong>501 {@code feature_disabled}</strong>, never 404 — see
 * {@code graal.systems.app.disabled}. Exception since 2026-11-04 (ADR 0107): an
 * inner class under {@link RuntimeFlag} keeps its configuration in the context, and it is
 * {@code RuntimeFlagGate} that neutralizes at startup what it serves (routes, web filters, ports) — same
 * 501.</p>
 *
 * <p>Reference inventory: {@code backend/FLAGS.md}. This module carries 22: 20 under a
 * flag, and 2 imported without a flag — the {@code ApiConfiguration} of code and system.</p>
 *
 * <p><strong>Why some configurations have no flag</strong> (C7, 2026-09-28): they
 * define NO bean (at most a {@code @PostConstruct} that registers BouncyCastle). Their
 * flag set to {@code false} switched nothing off and no operation could answer 501: it was
 * a switch that lies. {@code FeatureFlagsContractTest#everyFlagCutsSomething} now
 * refuses a flag whose configuration is empty. They remain imported: their module
 * carries the ports and models that the others need.</p>
 */
@Configuration(proxyBeanMethods = false)
@Import({
        graal.systems.code.ApiConfiguration.class,
        WorkloadsModule.CodeDomain.class,
        WorkloadsModule.CodeExtensionsEtlInterpreter.class,
        WorkloadsModule.CodeExtensionsRestApi.class,
        graal.systems.system.ApiConfiguration.class,
        WorkloadsModule.SystemDomain.class,
        WorkloadsModule.SystemExtensionsAdminRestApi.class,
        WorkloadsModule.SystemExtensionsApiDocs.class,
        WorkloadsModule.SystemExtensionsBaremetalK8s.class,
        WorkloadsModule.SystemExtensionsCommonRestApi.class,
        WorkloadsModule.SystemExtensionsDataRestApi.class,
        WorkloadsModule.SystemExtensionsJdbcJobStorage.class,
        WorkloadsModule.SystemExtensionsJdbcSecretStorage.class,
        WorkloadsModule.SystemExtensionsJdbcTimeline.class,
        WorkloadsModule.SystemExtensionsKubernetesScheduler.class,
        WorkloadsModule.SystemExtensionsMlflowProxy.class,
        WorkloadsModule.SystemExtensionsWorkspaceProxy.class,
        WorkloadsModule.SystemExtensionsRemoteCode.class,
        WorkloadsModule.SystemExtensionsRestApi.class,
        WorkloadsModule.SystemExtensionsS3DataBlobStorage.class,
        WorkloadsModule.SystemExtensionsS3LibraryBlobStorage.class,
        WorkloadsModule.SystemExtensionsS3ModelBlobStorage.class,
        WorkloadsModule.SystemExtensionsS3ProjectBlobStorage.class
})
public class WorkloadsModule {

    /** code/domain — graal.systems.code.domain.DomainConfiguration — flag graal.code.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.domain.enabled")
    @Import(graal.systems.code.domain.DomainConfiguration.class)
    public static class CodeDomain {
    }

    /** code/extensions/etl-interpreter — graal.systems.code.etl.EtlCodeInterpreterConfig — flag graal.code.etl-interpreter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.etl-interpreter.enabled")
    @Import(graal.systems.code.etl.EtlCodeInterpreterConfig.class)
    public static class CodeExtensionsEtlInterpreter {
    }

    /** code/extensions/rest-api — graal.systems.code.api.RestApiConfig — flag graal.code.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.rest-api.enabled")
    @Import(graal.systems.code.api.RestApiConfig.class)
    public static class CodeExtensionsRestApi {
    }

    /** system/domain — graal.systems.system.domain.DomainConfiguration — flag graal.system.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.domain.enabled")
    @Import({graal.systems.system.domain.DomainConfiguration.class,
            // The database kinds of the add-on modules (ADR 0140), checked at startup, same flag.
            graal.systems.system.DatabaseKinds.class,
            // The SQL engines of the warehouses (ADR 0020, 2026-09-30), under the flag of the domain that
            // uses them: when off, its port receives the 501 stub of DisabledModulePorts.
            graal.systems.system.sql.SqlEngineConfig.class,
            // The Iceberg REST facade (ADR 0029, 2026-10-02), same flag: switched off with the domain.
            graal.systems.system.iceberg.IcebergRestConfig.class,
            // The questions of the dedicated engines before they read (ADR 0133), same flag: /api/v1/lake-decisions.
            graal.systems.system.lake.LakeDecisionConfig.class,
            // The SQL endpoint for BI tools (ADR 0139), same flag; graal.lake.sql-endpoint.enabled is false by default.
            graal.systems.system.api.sqlendpoint.SqlEndpointConfig.class,
            // The login theme of a tenant's realm (F9.11, 2026-10-10), same flag.
            graal.systems.system.keycloak.KeycloakThemeConfig.class,
            graal.systems.system.connection.ConnectionProbeConfig.class,
            // Kafka and Pulsar stream inspection (#607), same flag. Imported HERE and not by ConnectionProbeConfig:
            // an adapter does not import another adapter (HexagonalArchitectureTest, R3).
            graal.systems.system.stream.StreamInspectorConfig.class,
            // The YARN bridge (ADR 0054, 2026-10-10), same flag: its /yarn/v1 routes and token issuance.
            graal.systems.system.yarn.YarnBridgeConfig.class,
            // The event-driven edge (ADR 0085, lot E1), same flag: agent mode, outbox, /api/v1/edge
            // routes and broker hook. graal.edge.enabled (false by default) only switches off AMQP.
            graal.systems.system.edge.EdgeConfig.class})
    public static class SystemDomain {
    }

    /** system/extensions/admin-rest-api — graal.systems.system.api.admin.AdminRestApiConfig — flag graal.system.admin-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.admin-rest-api.enabled")
    @Import(graal.systems.system.api.admin.AdminRestApiConfig.class)
    public static class SystemExtensionsAdminRestApi {
    }

    /** system/extensions/api-docs — graal.systems.system.doc.ApiDocConfiguration — flag graal.system.api-docs.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.api-docs.enabled")
    @Import(graal.systems.system.doc.ApiDocConfiguration.class)
    public static class SystemExtensionsApiDocs {
    }

    /**
     * system/extensions/baremetal-k8s — graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig — flag
     * graal.system.baremetal-k8s.enabled.
     * CASCADES from graal.shared.kubernetes-core.enabled: this module injects the KubernetesUtils and
     * the KubernetesClientFactory of kubernetes-core. When the Kubernetes foundation is off, this module is
     * off too, and its ports answer 501 (DisabledModulePorts) instead of preventing startup (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.baremetal-k8s.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import(graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig.class)
    public static class SystemExtensionsBaremetalK8s {
    }

    /** system/extensions/common-rest-api — graal.systems.system.api.common.CommonRestApiConfig — flag graal.system.common-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.common-rest-api.enabled")
    @Import(graal.systems.system.api.common.CommonRestApiConfig.class)
    public static class SystemExtensionsCommonRestApi {
    }

    /**
     * system/extensions/data-rest-api — graal.systems.system.api.data.DataRestApiConfig — flag
     * graal.system.data-rest-api.enabled.
     * CASCADES from graal.system.common-rest-api.enabled: DataHandler injects the
     * TenantWebArgumentResolver of common-rest-api. When common is off, this module is off too, and its
     * routes fall into the contract fallback (501) instead of preventing startup (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.data-rest-api.enabled", "graal.system.common-rest-api.enabled"})
    @Import(graal.systems.system.api.data.DataRestApiConfig.class)
    public static class SystemExtensionsDataRestApi {
    }

    /** system/extensions/jdbc-job-storage — graal.systems.system.storage.job.jdbc.JobStorageConfig — flag graal.system.jdbc-job-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-job-storage.enabled")
    @Import(graal.systems.system.storage.job.jdbc.JobStorageConfig.class)
    public static class SystemExtensionsJdbcJobStorage {
    }

    /** system/extensions/jdbc-secret-storage — graal.systems.system.storage.secret.jdbc.SecretStorageConfig — flag graal.system.jdbc-secret-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-secret-storage.enabled")
    @Import(graal.systems.system.storage.secret.jdbc.SecretStorageConfig.class)
    public static class SystemExtensionsJdbcSecretStorage {
    }

    /**
     * system/api/mlflow — graal.systems.system.api.mlflow.MlflowProxyConfig — flag
     * graal.system.mlflow-proxy.enabled. The MLflow proxy (decision D3): {@code /mlflow/<tenant>/<project>/**} to
     * the internal OSS MLflow server, graal token and permission on the project required. When off: {@code
     * /mlflow/**} answers 501 (DisabledRoutes). Mounted without a server ({@code graal.mlflow.url} empty): 501 too.
     * With it, MLflow as a STORE ({@code system.mlflow.MlflowStoreConfig}, ADR 0042): the model
     * registry of {@code /api/v1/models}; when off, its ports answer 501.
     * Decided at run time (ADR 0107, lot 2): when off, {@code RuntimeFlagGate} neutralizes the proxy route and
     * filter, replaces the model registry with a 501 stub and hands the experiments back to the PostgreSQL
     * store (MLflow's experiment port delegates to the other adapter, as if it were absent).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.mlflow-proxy.enabled")
    @Import({graal.systems.system.api.mlflow.MlflowProxyConfig.class, graal.systems.system.mlflow.MlflowStoreConfig.class})
    public static class SystemExtensionsMlflowProxy {
    }

    /**
     * system/api/workspace — graal.systems.system.api.workspace.WorkspaceProxyConfig — flag
     * graal.system.workspace-proxy.enabled.
     * The workspaces served by graal-api (ADR 0028): {@code /api/w/<id>/**}, signed session cookie
     * issued after {@code /workspace/edit}. Without a key ({@code platform.workspace.proxy-cookie-secret}):
     * 501 {@code feature_disabled}. CASCADES from graal.shared.kubernetes-core.enabled: the relay
     * finds the workspace in the runs namespace ({@code NamespaceUtils}). Decided at run time (ADR 0107,
     * lot 2): the cascade too is read at startup; the filter receives {@code NamespaceUtils} through an
     * {@code ObjectProvider}, absent when {@code shared.kubernetes-core} is switched off AT BUILD (frozen
     * condition).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.workspace-proxy.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import(graal.systems.system.api.workspace.WorkspaceProxyConfig.class)
    public static class SystemExtensionsWorkspaceProxy {
    }

    /** system/extensions/jdbc-timeline — graal.systems.system.timeline.local.TimelineConfig — flag graal.system.jdbc-timeline.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-timeline.enabled")
    @Import(graal.systems.system.timeline.local.TimelineConfig.class)
    public static class SystemExtensionsJdbcTimeline {
    }

    /**
     * system/extensions/kubernetes-scheduler — graal.systems.system.scheduler.k8s.KubernetesConfig — flag
     * graal.system.kubernetes-scheduler.enabled.
     * CASCADES from graal.shared.kubernetes-core.enabled, for the same reason as baremetal-k8s:
     * the scheduler can do nothing without the Kubernetes client (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.kubernetes-scheduler.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import({graal.systems.system.scheduler.k8s.KubernetesConfig.class,
            // The internal scheduler of cron jobs (R2.3, ADR 0018), under the SAME flag.
            graal.systems.system.scheduler.planning.PlanningConfig.class})
    public static class SystemExtensionsKubernetesScheduler {
    }

    /** system/extensions/remote-code — graal.systems.system.code.remote.CodeConfig — flag graal.system.remote-code.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.remote-code.enabled")
    @Import(graal.systems.system.code.remote.CodeConfig.class)
    public static class SystemExtensionsRemoteCode {
    }

    /**
     * system/extensions/rest-api — graal.systems.system.api.RestApiConfig — flag graal.system.rest-api.enabled.
     * CASCADES from graal.system.common-rest-api.enabled: 27 handlers of this module inject the
     * TenantWebArgumentResolver of common-rest-api. When common is off, this module is off too, and its
     * routes fall into the contract fallback (501) instead of preventing startup (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.rest-api.enabled", "graal.system.common-rest-api.enabled"})
    @Import(graal.systems.system.api.RestApiConfig.class)
    public static class SystemExtensionsRestApi {
    }

    /** system/extensions/s3-data-blob-storage — graal.systems.system.blob.s3.S3DataBlobStorageConfig — flag graal.system.s3-data-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-data-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3DataBlobStorageConfig.class)
    public static class SystemExtensionsS3DataBlobStorage {
    }

    /** system/extensions/s3-library-blob-storage — graal.systems.system.blob.s3.S3LibraryBlobStorageConfig — flag graal.system.s3-library-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-library-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3LibraryBlobStorageConfig.class)
    public static class SystemExtensionsS3LibraryBlobStorage {
    }

    /** system/extensions/s3-model-blob-storage — graal.systems.system.blob.s3.S3ModelBlobStorageConfig — flag graal.system.s3-model-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-model-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3ModelBlobStorageConfig.class)
    public static class SystemExtensionsS3ModelBlobStorage {
    }

    /** system/extensions/s3-project-blob-storage — graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig — flag graal.system.s3-project-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-project-blob-storage.enabled")
    @Import(graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig.class)
    public static class SystemExtensionsS3ProjectBlobStorage {
    }
}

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
 * Module <strong>workloads</strong> — projets, jobs, runs, workflows, secrets, librairies, runtimes, ordonnanceur Kubernetes, stockage S3, editeur low-code.
 *
 * <p>Etape 2 de l'ordre anti-casse du plan : les configurations ne sont plus decouvertes par
 * auto-configuration, elles sont <strong>importees explicitement</strong>, une par une. La liste
 * ci-dessous EST le tableau des drapeaux : une ligne = une configuration = une propriete
 * {@code graal.<service>.<module>.enabled}. Mettre la propriete a {@code false} retire la
 * configuration du contexte. Le contrat reste stable : une route dont l'adaptateur est absent
 * repond <strong>501 {@code feature_disabled}</strong>, jamais 404 — voir
 * {@code graal.systems.app.disabled}. Exception depuis le 2026-11-04 (ADR 0107) : une
 * classe interne sous {@link RuntimeFlag} garde sa configuration dans le contexte, et c'est
 * {@code RuntimeFlagGate} qui neutralise au demarrage ce qu'elle sert (routes, filtres web, ports) — meme 501.</p>
 *
 * <p>Inventaire de reference : {@code backend/FLAGS.md}. Ce module en porte 22 : 20 sous
 * drapeau, et 2 importees sans drapeau — les {@code ApiConfiguration} de code et de system.</p>
 *
 * <p><strong>Pourquoi certaines configurations n'ont pas de drapeau</strong> (C7, 2026-09-28) : elles
 * ne definissent AUCUN bean (au plus un {@code @PostConstruct} qui enregistre BouncyCastle). Leur
 * drapeau a {@code false} ne coupait rien et aucune operation ne pouvait repondre 501 : c'etait
 * un interrupteur qui ment. {@code FeatureFlagsContractTest#everyFlagCutsSomething} refuse
 * desormais un drapeau dont la configuration est vide. Elles restent importees : leur module
 * porte les ports et les modeles dont les autres ont besoin.</p>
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

    /** code/domain — graal.systems.code.domain.DomainConfiguration — drapeau graal.code.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.domain.enabled")
    @Import(graal.systems.code.domain.DomainConfiguration.class)
    public static class CodeDomain {
    }

    /** code/extensions/etl-interpreter — graal.systems.code.etl.EtlCodeInterpreterConfig — drapeau graal.code.etl-interpreter.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.etl-interpreter.enabled")
    @Import(graal.systems.code.etl.EtlCodeInterpreterConfig.class)
    public static class CodeExtensionsEtlInterpreter {
    }

    /** code/extensions/rest-api — graal.systems.code.api.RestApiConfig — drapeau graal.code.rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.code.rest-api.enabled")
    @Import(graal.systems.code.api.RestApiConfig.class)
    public static class CodeExtensionsRestApi {
    }

    /** system/domain — graal.systems.system.domain.DomainConfiguration — drapeau graal.system.domain.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.domain.enabled")
    @Import({graal.systems.system.domain.DomainConfiguration.class,
            // Les moteurs SQL des entrepôts (ADR 0020, 2026-09-30), sous le drapeau du domaine qui
            // s'en sert : coupé, son port reçoit le bouchon 501 de DisabledModulePorts.
            graal.systems.system.sql.SqlEngineConfig.class,
            // La façade REST Iceberg (ADR 0029, 2026-10-02), même drapeau : coupée avec le domaine.
            graal.systems.system.iceberg.IcebergRestConfig.class,
            // Le thème de connexion du realm d'un locataire (F9.11, 2026-10-10), même drapeau.
            graal.systems.system.keycloak.KeycloakThemeConfig.class,
            graal.systems.system.connection.ConnectionProbeConfig.class,
            // L'inspection des flux Kafka et Pulsar (#607), même drapeau. Importée ICI et pas par ConnectionProbeConfig :
            // un adaptateur n'importe pas un autre adaptateur (HexagonalArchitectureTest, R3).
            graal.systems.system.stream.StreamInspectorConfig.class,
            // Le pont YARN (ADR 0054, 2026-10-10), même drapeau : ses routes /yarn/v1 et l'émission des jetons.
            graal.systems.system.yarn.YarnBridgeConfig.class,
            // L'edge événementiel (ADR 0085, lot E1), même drapeau : mode agent, boîte d'envoi, routes
            // /api/v1/edge et hook du broker. graal.edge.enabled (faux par défaut) ne coupe que l'AMQP.
            graal.systems.system.edge.EdgeConfig.class})
    public static class SystemDomain {
    }

    /** system/extensions/admin-rest-api — graal.systems.system.api.admin.AdminRestApiConfig — drapeau graal.system.admin-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.admin-rest-api.enabled")
    @Import(graal.systems.system.api.admin.AdminRestApiConfig.class)
    public static class SystemExtensionsAdminRestApi {
    }

    /** system/extensions/api-docs — graal.systems.system.doc.ApiDocConfiguration — drapeau graal.system.api-docs.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.api-docs.enabled")
    @Import(graal.systems.system.doc.ApiDocConfiguration.class)
    public static class SystemExtensionsApiDocs {
    }

    /**
     * system/extensions/baremetal-k8s — graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig — drapeau graal.system.baremetal-k8s.enabled.
     * En CASCADE sur graal.shared.kubernetes-core.enabled : ce module injecte le KubernetesUtils et
     * la KubernetesClientFactory de kubernetes-core. Le socle Kubernetes coupe, ce module l'est
     * aussi, et ses ports repondent 501 (DisabledModulePorts) au lieu d'empecher le demarrage (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.baremetal-k8s.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import(graal.systems.system.baremetal.k8s.BareMetalKubernetesConfig.class)
    public static class SystemExtensionsBaremetalK8s {
    }

    /** system/extensions/common-rest-api — graal.systems.system.api.common.CommonRestApiConfig — drapeau graal.system.common-rest-api.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.common-rest-api.enabled")
    @Import(graal.systems.system.api.common.CommonRestApiConfig.class)
    public static class SystemExtensionsCommonRestApi {
    }

    /**
     * system/extensions/data-rest-api — graal.systems.system.api.data.DataRestApiConfig — drapeau graal.system.data-rest-api.enabled.
     * En CASCADE sur graal.system.common-rest-api.enabled : DataHandler injecte le
     * TenantWebArgumentResolver de common-rest-api. Common coupe, ce module l'est aussi, et ses
     * routes tombent dans le repli du contrat (501) au lieu d'empecher le demarrage (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.data-rest-api.enabled", "graal.system.common-rest-api.enabled"})
    @Import(graal.systems.system.api.data.DataRestApiConfig.class)
    public static class SystemExtensionsDataRestApi {
    }

    /** system/extensions/jdbc-job-storage — graal.systems.system.storage.job.jdbc.JobStorageConfig — drapeau graal.system.jdbc-job-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-job-storage.enabled")
    @Import(graal.systems.system.storage.job.jdbc.JobStorageConfig.class)
    public static class SystemExtensionsJdbcJobStorage {
    }

    /** system/extensions/jdbc-secret-storage — graal.systems.system.storage.secret.jdbc.SecretStorageConfig — drapeau graal.system.jdbc-secret-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-secret-storage.enabled")
    @Import(graal.systems.system.storage.secret.jdbc.SecretStorageConfig.class)
    public static class SystemExtensionsJdbcSecretStorage {
    }

    /**
     * system/api/mlflow — graal.systems.system.api.mlflow.MlflowProxyConfig — drapeau graal.system.mlflow-proxy.enabled.
     * Le proxy MLflow (decision D3) : {@code /mlflow/<locataire>/<projet>/**} vers le serveur MLflow
     * OSS interne, jeton graal et droit sur le projet exiges. Coupe : {@code /mlflow/**} repond 501
     * (DisabledRoutes). Monte sans serveur ({@code graal.mlflow.url} vide) : 501 aussi.
     * Avec lui, MLflow comme MAGASIN ({@code system.mlflow.MlflowStoreConfig}, ADR 0042) : le registre de
     * modeles de {@code /api/v1/models} ; coupe, ses ports repondent 501.
     * Decide a l'execution (ADR 0107, lot 2) : coupe, {@code RuntimeFlagGate} neutralise la route et le filtre
     * du proxy, remplace le registre de modeles par un bouchon 501 et rend les experiences au magasin
     * PostgreSQL (le port d'experiences de MLflow delegue a l'autre adaptateur, comme s'il etait absent).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.mlflow-proxy.enabled")
    @Import({graal.systems.system.api.mlflow.MlflowProxyConfig.class, graal.systems.system.mlflow.MlflowStoreConfig.class})
    public static class SystemExtensionsMlflowProxy {
    }

    /**
     * system/api/workspace — graal.systems.system.api.workspace.WorkspaceProxyConfig — drapeau graal.system.workspace-proxy.enabled.
     * Les espaces de travail servis par graal-api (ADR 0028) : {@code /api/w/<id>/**}, cookie de
     * session signé émis après {@code /workspace/edit}. Sans clé ({@code platform.workspace.proxy-cookie-secret}) :
     * 501 {@code feature_disabled}. En CASCADE sur graal.shared.kubernetes-core.enabled : le relais
     * trouve l'espace dans le namespace des runs ({@code NamespaceUtils}). Decide a l'execution (ADR 0107,
     * lot 2) : la cascade aussi est lue au demarrage ; le filtre recoit {@code NamespaceUtils} par un
     * {@code ObjectProvider}, absent quand {@code shared.kubernetes-core} est coupe AU BUILD (condition figee).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.workspace-proxy.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import(graal.systems.system.api.workspace.WorkspaceProxyConfig.class)
    public static class SystemExtensionsWorkspaceProxy {
    }

    /** system/extensions/jdbc-timeline — graal.systems.system.timeline.local.TimelineConfig — drapeau graal.system.jdbc-timeline.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.jdbc-timeline.enabled")
    @Import(graal.systems.system.timeline.local.TimelineConfig.class)
    public static class SystemExtensionsJdbcTimeline {
    }

    /**
     * system/extensions/kubernetes-scheduler — graal.systems.system.scheduler.k8s.KubernetesConfig — drapeau graal.system.kubernetes-scheduler.enabled.
     * En CASCADE sur graal.shared.kubernetes-core.enabled, pour la meme raison que baremetal-k8s :
     * l'ordonnanceur ne sait rien faire sans le client Kubernetes (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.kubernetes-scheduler.enabled", "graal.shared.kubernetes-core.enabled"})
    @Import({graal.systems.system.scheduler.k8s.KubernetesConfig.class,
            // Le planificateur interne des jobs cron (R2.3, ADR 0018), sous le MÊME drapeau.
            graal.systems.system.scheduler.planning.PlanningConfig.class})
    public static class SystemExtensionsKubernetesScheduler {
    }

    /** system/extensions/remote-code — graal.systems.system.code.remote.CodeConfig — drapeau graal.system.remote-code.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.remote-code.enabled")
    @Import(graal.systems.system.code.remote.CodeConfig.class)
    public static class SystemExtensionsRemoteCode {
    }

    /**
     * system/extensions/rest-api — graal.systems.system.api.RestApiConfig — drapeau graal.system.rest-api.enabled.
     * En CASCADE sur graal.system.common-rest-api.enabled : 27 handlers de ce module injectent le
     * TenantWebArgumentResolver de common-rest-api. Common coupe, ce module l'est aussi, et ses
     * routes tombent dans le repli du contrat (501) au lieu d'empecher le demarrage (C7).
     */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag({"graal.system.rest-api.enabled", "graal.system.common-rest-api.enabled"})
    @Import(graal.systems.system.api.RestApiConfig.class)
    public static class SystemExtensionsRestApi {
    }

    /** system/extensions/s3-data-blob-storage — graal.systems.system.blob.s3.S3DataBlobStorageConfig — drapeau graal.system.s3-data-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-data-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3DataBlobStorageConfig.class)
    public static class SystemExtensionsS3DataBlobStorage {
    }

    /** system/extensions/s3-library-blob-storage — graal.systems.system.blob.s3.S3LibraryBlobStorageConfig — drapeau graal.system.s3-library-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-library-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3LibraryBlobStorageConfig.class)
    public static class SystemExtensionsS3LibraryBlobStorage {
    }

    /** system/extensions/s3-model-blob-storage — graal.systems.system.blob.s3.S3ModelBlobStorageConfig — drapeau graal.system.s3-model-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-model-blob-storage.enabled")
    @Import(graal.systems.system.blob.s3.S3ModelBlobStorageConfig.class)
    public static class SystemExtensionsS3ModelBlobStorage {
    }

    /** system/extensions/s3-project-blob-storage — graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig — drapeau graal.system.s3-project-blob-storage.enabled */
    @Configuration(proxyBeanMethods = false)
    @RuntimeFlag("graal.system.s3-project-blob-storage.enabled")
    @Import(graal.systems.system.blob.project.s3.S3ProjectBlobStorageConfig.class)
    public static class SystemExtensionsS3ProjectBlobStorage {
    }
}

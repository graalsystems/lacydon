package graal.systems.system.scheduler.k8s;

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

import graal.systems.system.*;
import graal.systems.system.Table;
import graal.systems.system.adapter.DataWarehouseSchedulerAdapter;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.adapter.MetaRepositoryAdapter;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.common.SlugUtils;
import graal.systems.core.*;
import graal.systems.core.Secret;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomStringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class KubernetesDataWarehouseSchedulerAdapter implements DataWarehouseSchedulerAdapter {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final IdentityRepositoryAdapter identityRepositoryAdapter;
    private final MetaRepositoryAdapter metaRepositoryAdapter;
    private final KubernetesUtils kubernetesUtils;
    private final SharedPublicUrlsUtils sharedPublicUrlsUtils;
    private final NamespaceUtils namespaceUtils;
    private final NetworkUtils networkUtils;

    @Value("${keycloak.auth-endpoint-internal}")
    private String authEndpointInternal;
    @Value("${keycloak.auth-endpoint}")
    private String authEndpoint;

    @Value("${platform.ips}")
    private List<String> platformIps;
    @Value("${platform.docker-config-json}")
    private String dockerConfigJson;

    @Value("${ingress.namespace}")
    private String ingressNamespace;
    @Value("${starburst.docker-config-json}")
    private String starburstDockerConfigJson;
    @Value("${starburst.meta-proxy-version}")
    private String starburstMetaProxyVersion;
    // S0: Starburst registry credentials, previously in clear in starburst.config.yaml.ftl
    @Value("${starburst.registry-username}")
    private String starburstRegistryUsername;
    @Value("${starburst.registry-password}")
    private String starburstRegistryPassword;

    @Override
    public Mono<Void> update(Tenant tenant, DataWarehouse dataWarehouse) {
        return Mono.zip(
                        this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId()),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId()),
                        this.identityRepositoryAdapter.findIdentityById(tenant, dataWarehouse.getIdentityId())
                )
                .flatMap(t4 -> {
                    Infrastructure infrastructure = t4.getT1();
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, infrastructure, this.namespaceUtils, "data warehouse");
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    KubernetesTarget target = (KubernetesTarget) infrastructure.getTarget();
                    Identity identity = t4.getT3();

                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                                String key = Utils.sig40(dataWarehouse.getId());

                                // TODO

                                return dataWarehouse;
                            })
                            .subscribeOn(Schedulers.boundedElastic());
                })
                .then();
    }

    @Override
    public Flux<Table> findTables(Tenant tenant, DataWarehouse dataWarehouse, Secret password) {
        String url = JdbcUtils.getUrl(dataWarehouse, tenant, this.sharedPublicUrlsUtils);

        List<Table> tables = new ArrayList<>();

        try (Connection conn = DriverManager.getConnection(url, dataWarehouse.getUsername(), new String(Base64.getDecoder().decode(password.getData()), StandardCharsets.UTF_8));
             Statement stmt = conn.createStatement();

             ResultSet rs = stmt.executeQuery(JdbcUtils.getListTablesQuery(dataWarehouse))) {

            String columnTableName = JdbcUtils.getColumnTableName(dataWarehouse);

            while (rs.next()) {
                String tablename = rs.getString(columnTableName);
                Table table = new Table();
                table.setName(tablename);
                tables.add(table);
            }
        } catch (SQLException e) {
            log.warn("Can not list tables", e);
            return Flux.error(e);
        }

        return Flux.fromIterable(tables);
    }

    @Override
    public Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, Secret adminPassword, List<FirewallRule> rules) {
        // Debt 53 (2026-10-03): the legacy Starburst deployment puts into graal-run a Hive metastore
        // proxy per layer pulled from docker.io (graalsystems/meta-proxy, metastore.proxy.container.yaml.ftl),
        // outside Harbor. Switched off as 501 here too (the domain already refuses before any write): no
        // call must reach the Kubernetes client through this path anymore.
        if (dataWarehouse.getOptions() instanceof StarburstOptions) {
            return Mono.error(() -> new FeatureDisabledException("datawarehouse.starburst"));
        }
        return Mono.zip(
                        this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId()),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(e -> e.getId()),
                        this.identityRepositoryAdapter.findIdentityById(tenant, dataWarehouse.getIdentityId()),
                        this.metaRepositoryAdapter.findLayers(tenant).collectList()
                )
                .flatMap(t4 -> {
                    Infrastructure infrastructure = t4.getT1();
                    Optional<graal.systems.core.InternalException> refused = RelayedWorkloads.refusal(tenant, infrastructure, this.namespaceUtils, "data warehouse");
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    KubernetesTarget target = (KubernetesTarget) infrastructure.getTarget();
                    Identity identity = t4.getT3();

                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                                String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                                String key = Utils.sig40(dataWarehouse.getId());

                                // Secrets
                                io.fabric8.kubernetes.api.model.Secret dockerconfigjson = new SecretBuilder()
                                        .withNewMetadata()
                                        .withName(dataWarehouse.getId() + "-s")
                                        .withNamespace(namespace)
                                        .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
                                        .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                                        .endMetadata()
                                        .addToData(".dockerconfigjson", Base64.getEncoder().encodeToString(this.dockerConfigJson.getBytes(StandardCharsets.UTF_8)))
                                        .withType("kubernetes.io/dockerconfigjson")
                                        .build();
                                kubernetesClient.secrets().inNamespace(namespace).resource(dockerconfigjson).create();

                                BCryptPasswordEncoder bCryptPasswordEncoder = new BCryptPasswordEncoder(BCryptPasswordEncoder.BCryptVersion.$2Y, 10);
                                String rawAdminPassword = new String(Base64.getDecoder().decode(adminPassword.getData()));
                                io.fabric8.kubernetes.api.model.Secret adminPasswordSecret = new SecretBuilder()
                                        .withNewMetadata()
                                        .withName(key + "-dwh-authentication")
                                        .withNamespace(namespace)
                                        .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
                                        .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                                        .endMetadata()
                                        .addToData("password.db", Base64.getEncoder().encodeToString((dataWarehouse.getUsername() + ":" + bCryptPasswordEncoder.encode(rawAdminPassword)).getBytes(StandardCharsets.UTF_8)))
                                        .build();
                                kubernetesClient.secrets().inNamespace(namespace).resource(adminPasswordSecret).create();

//                                // serviceaccount
//                                String serviceAccount = dataWarehouse.getId() + "-sa";
//                                if (kubernetesClient.serviceAccounts().inNamespace(namespace).withName(serviceAccount).get() == null) {
//                                    ServiceAccount sa = new ServiceAccountBuilder()
//                                            .withNewMetadata()
//                                            .withName(serviceAccount)
//                                            .withNamespace(namespace)
//                                            .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
//                                            .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
//                                            .endMetadata()
//                                            .build();
//                                    kubernetesClient.serviceAccounts().create(sa);
//                                }
//                                if (kubernetesClient.rbac().clusterRoleBindings().inNamespace(namespace).withName(serviceAccount).get() == null) {
//                                    ClusterRoleBinding crb = new ClusterRoleBindingBuilder()
//                                            .withNewMetadata()
//                                            .withName(serviceAccount)
//                                            .withNamespace(namespace)
//                                            .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
//                                            .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
//                                            .endMetadata()
//                                            .addNewSubject()
//                                            .withName(serviceAccount)
//                                            .withKind("ServiceAccount")
//                                            .withNamespace(namespace)
//                                            .endSubject()
//                                            .withNewRoleRef()
//                                            .withApiGroup("rbac.authorization.k8s.io")
//                                            .withName("edit")
//                                            .withKind("ClusterRole")
//                                            .endRoleRef()
//                                            .build();
//                                    kubernetesClient.rbac().clusterRoleBindings().create(crb);
//                                }

//                                String proxyClientSecret = tenant.getMetadata().any().get("proxy-client-secret").toString();

                                Map<String, Object> root = new HashMap<>();
                                root.put("tenant", tenant);
                                root.put("target", target);
                                root.put("infrastructureOrDevice", infrastructure);
                                root.put("identity", identity);
                                root.put("instanceTypes", t4.getT2());
                                root.put("authEndpoint", this.authEndpoint);
                                root.put("authUrl", this.authEndpointInternal);
//                                root.put("proxyClientId", this.proxyClientId);
//                                root.put("proxyClientSecret", proxyClientSecret);
                                root.put("datawarehouse", dataWarehouse);
                                root.put("key", key);
                                root.put("namespace", namespace);
                                root.put("platformIps", this.platformIps);
                                root.put("metaProxyVersion", this.starburstMetaProxyVersion);
                                root.put("firewallRules", rules);
                                root.put("kubeConfig", kubernetesClient.getConfiguration());
                                root.put("ingressNamespace", this.ingressNamespace);
                                root.put("publicUrl", this.sharedPublicUrlsUtils.getUrlFromInfrastructureWithPrefix(tenant.getId(), infrastructure.getId(), dataWarehouse.getId()));
                                root.put("publicHost", this.sharedPublicUrlsUtils.getHostFromInfrastructureWithPrefix(tenant.getId(), infrastructure.getId(), dataWarehouse.getId()));
                                root.put("sharedSecret", RandomStringUtils.randomAlphabetic(60));
                                root.put("adminPassword", rawAdminPassword);

                                URI metastoreEndpoint = URI.create((String) tenant.getMetadata().any().get("metastore-endpoint"));
                                root.put("thriftHost", metastoreEndpoint.getHost());
                                root.put("thriftPort", metastoreEndpoint.getPort());

                                preTokensHiveMetastore(kubernetesClient, tenant, namespace, root);

                                this.networkUtils.prepareNetworkPolicies(target, kubernetesClient, root, namespace);

//                                NetworkPolicy networkPolicyRun = kubernetesClient.network().networkPolicies().inNamespace(namespace)
//                                        .load(this.freemarkerRenderer.renderFromTemplate("dwh.network-policies.yaml.ftl", root))
//                                        .item();
//                                kubernetesClient.network().networkPolicies().inNamespace(namespace).resource(networkPolicyRun).create();

                                List<Layer> layers = t4.getT4();
                                AtomicInteger tcpPort = new AtomicInteger(9093);
                                AtomicInteger httpPort = new AtomicInteger(10090);
                                root.put("layers", layers.stream().map(l -> Map.of(
                                        "id", l.getId(),
                                        "name", SlugUtils.toText(l.getTechnicalName()),
                                        "tcpPort", tcpPort.getAndIncrement(),
                                        "httpPort", httpPort.getAndIncrement()
                                )).collect(Collectors.toList()));

                                if (dataWarehouse.getOptions() instanceof StarburstOptions) {

                                    root.put("registry", "harbor.starburstdata.net/starburstdata");
                                    root.put("image", "starburst-enterprise");
                                    root.put("version", "429-e.1");
                                    root.put("starburstRegistryUsername", this.starburstRegistryUsername);
                                    root.put("starburstRegistryPassword", this.starburstRegistryPassword);
                                    // S0: password of the insights database (in-cluster), previously hard-coded in the templates
                                    root.put("insightsDbPassword", RandomStringUtils.randomAlphanumeric(32));

                                    io.fabric8.kubernetes.api.model.Secret starburstDockerconfigjson = new SecretBuilder()
                                            .withNewMetadata()
                                            .withName(dataWarehouse.getId() + "-sb-s")
                                            .withNamespace(namespace)
                                            .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
                                            .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                                            .endMetadata()
                                            .addToData(".dockerconfigjson", this.starburstDockerConfigJson)
                                            .withType("kubernetes.io/dockerconfigjson")
                                            .build();
                                    kubernetesClient.secrets().inNamespace(namespace).resource(starburstDockerconfigjson).create();

                                    // Common
                                    ConfigMap licenceConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.licence.json.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(licenceConfigMap).create();

                                    ConfigMap configConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.config.yaml.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(configConfigMap).create();

                                    ConfigMap proxyConfigConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("metastore.proxy.config.yaml.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(proxyConfigConfigMap).create();

                                    // Postgres
                                    ConfigMap initPostgresConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.postgres.init.yaml.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(initPostgresConfigMap).create();

                                    Deployment postgresDeployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.postgres.deployment.yaml.ftl", root)).item();
                                    kubernetesClient.apps().deployments().inNamespace(namespace).resource(postgresDeployment).create();

                                    io.fabric8.kubernetes.api.model.Service postgresService = kubernetesClient.services().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.postgres.service.yaml.ftl", root)).item();
                                    kubernetesClient.services().inNamespace(namespace).resource(postgresService).create();

                                    // Coordinator
                                    ConfigMap prometheusCoordinatorConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.coordinator.prometheus.yaml.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(prometheusCoordinatorConfigMap).create();

                                    io.fabric8.kubernetes.api.model.Service prometheusCoordinatorService = kubernetesClient.services().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.coordinator.prometheus.service.yaml.ftl", root)).item();
                                    kubernetesClient.services().inNamespace(namespace).resource(prometheusCoordinatorService).create();

                                    Deployment coordinatorDeployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.coordinator.deployment.yaml.ftl", root)).item();
                                    kubernetesClient.apps().deployments().inNamespace(namespace).resource(coordinatorDeployment).create();

                                    io.fabric8.kubernetes.api.model.Service coordinatorService = kubernetesClient.services().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.coordinator.service.yaml.ftl", root)).item();
                                    kubernetesClient.services().inNamespace(namespace).resource(coordinatorService).create();

                                    Ingress coordinatorIngress = kubernetesClient.network().v1().ingresses().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.coordinator.ingress.yaml.ftl", root)).item();
                                    kubernetesClient.network().v1().ingresses().inNamespace(namespace).resource(coordinatorIngress).create();

                                    // Worker
                                    ConfigMap prometheusWorkerConfigMap = kubernetesClient.configMaps().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.worker.prometheus.yaml.ftl", root)).item();
                                    kubernetesClient.configMaps().inNamespace(namespace).resource(prometheusWorkerConfigMap).create();

                                    io.fabric8.kubernetes.api.model.Service prometheusWorkerService = kubernetesClient.services().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.worker.prometheus.service.yaml.ftl", root)).item();
                                    kubernetesClient.services().inNamespace(namespace).resource(prometheusWorkerService).create();

                                    Deployment workerDeployment = kubernetesClient.apps().deployments().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.worker.deployment.yaml.ftl", root)).item();
                                    kubernetesClient.apps().deployments().inNamespace(namespace).resource(workerDeployment).create();

                                    io.fabric8.kubernetes.api.model.Service workerService = kubernetesClient.services().inNamespace(namespace)
                                            .load(this.freemarkerRenderer.renderFromTemplate("starburst.worker.service.yaml.ftl", root)).item();
                                    kubernetesClient.services().inNamespace(namespace).resource(workerService).create();

                                } else {
                                    // ADR 0100, lot 2: the legacy Trino (docker.io/trinodb/trino, Ingress, graal-run) is removed.
                                    // A dedicated Trino goes through KubernetesManagedSqlEngineSchedulerAdapter; a trino without
                                    // infrastructure is a schema of the platform's Trino. This path is no longer called.
                                    throw new FeatureDisabledException("datawarehouse.trino");
                                }
                                return dataWarehouse;
                            })
                            .subscribeOn(Schedulers.boundedElastic());
                });
    }

    @Override
    public Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());

                        String key = Utils.sig40(dataWarehouse.getId());

                        return kubernetesClient.apps()
                                .deployments()
                                .inNamespace(namespace)
                                .withName(key + "-dwh")
                                .scale(1);
                    });
                })
                .then();
    }

    @Override
    public Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());

                        String key = Utils.sig40(dataWarehouse.getId());

                        return kubernetesClient.apps()
                                .deployments()
                                .inNamespace(namespace)
                                .withName(key + "-dwh")
                                .scale(0);
                    });
                })
                .then();
    }

    private void preTokensHiveMetastore(KubernetesClient kubernetesClient, Tenant tenant, String
            namespace, Map<String, Object> root) {

        Identity identity = (Identity) root.get("identity");
        String authEndpointInternal = (String) root.get("authUrl");
        String realm = tenant.getRealm();

        String accessTokenUri = authEndpointInternal + "/realms/" + realm + "/protocol/openid-connect/token";


        // tokens-file
        byte[] res = HadoopUtils.getMetastoreCredentials(
                ClientCredentialsTokens.accessToken("datawarehouse-metastore", accessTokenUri, identity.getId(), identity.getSecret()));

        DataWarehouse dataWarehouse = (DataWarehouse) root.get("datawarehouse");
        ConfigMap hadoopTokenFileLocation = new ConfigMapBuilder()
                .withNewMetadata()
                .withNamespace(namespace)
                .withName(root.get("key") + "-tokens-hive-configmap")
                .addToLabels(KubernetesUtils.TENANT_ID, tenant.getId())
                .addToLabels(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId())
                .endMetadata()
                .addToBinaryData("tokens", Base64.getEncoder().encodeToString(res))
                .build();

        kubernetesClient.configMaps().resource(hadoopTokenFileLocation).create();
    }

    @Override
    public Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClientWhen(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());
                        return this.kubernetesUtils.deleteAllResourcesWithLabels(kubernetesClient, namespace, labels);
                    });
                })
                .then();
    }

    @Override
    public Mono<PagedLogs> getLogs(Tenant tenant, DataWarehouse dataWarehouse, String cursor) {
        return null;
    }

    @Override
    public Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse) {
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .flatMap(i -> {
                    KubernetesTarget target = (KubernetesTarget) i.getTarget();
                    return this.kubernetesClientFactory.usingKubeClient(target, kubernetesClient -> {
                        String namespace = this.namespaceUtils.getRunNamespace(tenant, target);
                        Map<String, String> labels = new HashMap<>();
                        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
                        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());

                        String key = Utils.sig40(dataWarehouse.getId());

                        String pattern;
                        if (dataWarehouse.getOptions() instanceof StarburstOptions) {
                            pattern = key + "-coordinator";
                        } else {
                            pattern = key + "-dwh";
                        }

                        Pod remotePod = kubernetesClient.pods()
                                .inNamespace(namespace)
                                .withLabels(labels)
                                .list().getItems().stream().filter(p -> p.getMetadata().getName().startsWith(pattern)).findFirst()
                                .orElse(null);

                        if (remotePod == null) {
                            log.debug("Status stopped: can not find pod starting with {} in namespace {}", pattern, namespace);
                            return "stopped";
                        }

                        List<ContainerStatus> containerStatuses = remotePod.getStatus().getContainerStatuses();
                        log.debug("Found pod {} in namespace {} with containers: ", remotePod.getMetadata().getName(), remotePod.getMetadata().getNamespace());
                        containerStatuses.forEach(cs -> {
                            log.debug("- {} -> started: {}/ready: {}", cs.getName(), cs.getStarted(), cs.getReady());
                        });
                        Optional<Boolean> status = containerStatuses.stream()
                                .map(s -> s.getStarted() && s.getReady())
                                .reduce((a, b) -> a && b);
                        return status.map(s -> s ? "running" : "stopped").orElse("unknown");
                    });
                });
    }
}

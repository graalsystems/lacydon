package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataConnection;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.KerberosIdentity;
import graal.systems.system.KerberosProjection;
import graal.systems.system.KerberosRealm;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.http.RecordedRequest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * ADR 0114, lot K3 — GARDE : graal ne lit JAMAIS le Secret d'une identité {@code cluster-secret}. Un run réel de
 * l'ordonnanceur, sur un apiserver simulé qui ENREGISTRE chaque requête, vers une infrastructure NON fiable dont le
 * namespace porte le Secret de la keytab : le Job part, son pod monte le Secret (volume, kubelet) dans {@code kinit}
 * seul, et AUCUNE requête fabric8 ne vise un Secret — ni ce Secret (get, list, watch), ni un Secret du run (aucune clé à
 * y mettre). Les jetons de délégation (K3b) : idem, sans {@code kinit}. Une keytab du coffre vers la même infrastructure
 * est refusée avant tout objet.
 */
@EnableKubernetesMockClient(crud = true)
class ClusterSecretRunTest {

    static KubernetesClient client;
    static KubernetesMockServer server;

    private static final String NAMESPACE = "equipe-client";
    private static final String SECRET = "svc-graal-keytab";

    @Test
    @DisplayName("keytab du cluster du client sur une infrastructure NON fiable : le run part, aucune requête sur un Secret, kinit seul monte le volume")
    void theSchedulerNeverTouchesTheSecretOfAnIdentity() throws Exception {
        PodSpec pod = launch("keytab");
        assertThat(pod.getVolumes()).filteredOn(v -> "krb5-keytab-source".equals(v.getName())).singleElement().satisfies(v -> {
            assertThat(v.getSecret().getSecretName()).isEqualTo(SECRET);
            assertThat(v.getSecret().getOptional()).isTrue();
            assertThat(v.getSecret().getDefaultMode()).isEqualTo(0440);
        });
        assertThat(pod.getInitContainers()).filteredOn(c -> c.getVolumeMounts().stream().anyMatch(m -> "krb5-keytab-source".equals(m.getName())))
                .extracting(io.fabric8.kubernetes.api.model.Container::getName).containsExactly("kinit");
    }

    @Test
    @DisplayName("jetons de délégation du cluster du client : le run part, aucune requête sur un Secret, ni kinit ni sidecar")
    void delegationTokensAreNeverReadEither() throws Exception {
        PodSpec pod = launch("delegation-token");
        assertThat(pod.getInitContainers()).extracting(io.fabric8.kubernetes.api.model.Container::getName)
                .contains("hadoop-tokens").doesNotContain("kinit", "krb5-renew");
    }

    @Test
    @DisplayName("une keytab du COFFRE vers la même infrastructure non fiable : INFRASTRUCTURE_NOT_TRUSTED, aucun objet, aucun secret lu")
    void aVaultKeytabIsRefusedBeforeAnything() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        KerberosIdentity vault = identity("keytab");
        vault.setSource("keytab");
        vault.setSecretId("secret-i1");
        vault.setInfrastructureId(null);
        vault.setSecretName(null);
        vault.setSecretKey(null);
        Infrastructure infrastructure = untrusted();
        KubernetesJobSchedulerAdapter scheduler = scheduler(infrastructure, connection(vault), secrets);
        assertThatThrownBy(() -> scheduler.run(tenant(), job(), TemplateModels.jobRun(), List.of()).block(Duration.ofSeconds(30)))
                .isInstanceOf(InternalException.class).hasMessageContaining("INFRASTRUCTURE_NOT_TRUSTED");
        Mockito.verifyNoInteractions(secrets);
        assertThat(client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems()).isEmpty();
    }

    private PodSpec launch(String content) throws Exception {
        // Un cluster récent (sidecar natif, ≥ 1.29).
        server.setVersionInfo(new io.fabric8.kubernetes.client.VersionInfo.Builder().withMajor("1").withMinor("31").build());
        // Le Secret du client existe dans son namespace (posé par lui, par kubectl) — graal ne doit jamais le demander.
        client.batch().v1().jobs().inNamespace(NAMESPACE).delete();
        client.configMaps().inNamespace(NAMESPACE).delete();
        client.network().networkPolicies().inNamespace(NAMESPACE).delete();
        client.secrets().inNamespace(NAMESPACE).withName(SECRET).delete();
        client.secrets().inNamespace(NAMESPACE).resource(new SecretBuilder().withNewMetadata().withName(SECRET).withNamespace(NAMESPACE)
                .endMetadata().addToData("svc-graal.keytab", "BQI=").build()).create();
        while (server.takeRequest(10, TimeUnit.MILLISECONDS) != null) {
            // les requêtes du décor
        }
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        JobRun result = scheduler(untrusted(), connection(identity(content)), secrets)
                .run(tenant(), job(), TemplateModels.jobRun(), List.of()).block(Duration.ofSeconds(30));
        assertThat(result).isNotNull();
        List<String> requests = new ArrayList<>();
        for (RecordedRequest r = server.takeRequest(100, TimeUnit.MILLISECONDS); r != null; r = server.takeRequest(100, TimeUnit.MILLISECONDS)) {
            requests.add(r.getMethod() + " " + r.getPath());
        }
        assertThat(requests).as("le run a parlé à l'apiserver").anyMatch(r -> r.startsWith("POST") && r.contains("/jobs"));
        assertThat(requests).as("AUCUNE requête sur un Secret : ni celui de l'identité, ni un Secret du run")
                .noneMatch(r -> r.contains("/secrets"));
        Mockito.verifyNoInteractions(secrets);
        List<io.fabric8.kubernetes.api.model.batch.v1.Job> jobs = client.batch().v1().jobs().inNamespace(NAMESPACE).list().getItems();
        assertThat(jobs).hasSize(1);
        assertThat(client.secrets().inNamespace(NAMESPACE).list().getItems()).extracting(s -> s.getMetadata().getName())
                .as("aucun <key>-run-credentials").containsExactly(SECRET);
        PodSpec pod = jobs.getFirst().getSpec().getTemplate().getSpec();
        for (io.fabric8.kubernetes.api.model.Container c : pod.getContainers()) {
            assertThat(c.getVolumeMounts()).as(c.getName()).noneMatch(m -> m.getName().endsWith("-source"));
        }
        client.batch().v1().jobs().inNamespace(NAMESPACE).delete();
        client.secrets().inNamespace(NAMESPACE).withName(SECRET).delete();
        return pod;
    }

    private static Infrastructure untrusted() {
        Infrastructure infrastructure = TemplateModels.infrastructure(NAMESPACE);
        infrastructure.setTrusted(false);
        infrastructure.setType("private");
        ((KubernetesTarget) infrastructure.getTarget()).setUntrusted(true);
        return infrastructure;
    }

    private static KerberosIdentity identity(String content) {
        KerberosIdentity i = new KerberosIdentity();
        i.setId("i-k3");
        i.setProjectId("project-id");
        i.setSource("cluster-secret");
        i.setPrincipal("svc-graal@AD.ACME.FR");
        i.setRealmId("realm-ad");
        i.setInfrastructureId(TemplateModels.jobRun().getInfrastructureId());
        i.setSecretName(SECRET);
        i.setSecretKey("svc-graal.keytab");
        i.setContent(content);
        return i;
    }

    /** La connexion hdfs, telle que la projette la lecture d'un run ({@code DataConnectionManager#project}). */
    private static DataConnection connection(KerberosIdentity identity) {
        KerberosRealm realm = new KerberosRealm();
        realm.setId("realm-ad");
        realm.setName("AD.ACME.FR");
        realm.setKdcs(List.of("10.9.8.7:88"));
        boolean tokens = "delegation-token".equals(identity.getContent());
        DataConnection c = new DataConnection();
        c.setId("dl");
        c.setProjectId("project-id");
        c.setType(DataConnection.HDFS);
        c.setHost("10.9.8.20");
        c.setKerberosIdentityId(identity.getId());
        c.setKerberosPrincipal(identity.getPrincipal());
        c.setKerberosKdcs(tokens ? List.of() : realm.getKdcs());
        c.setKerberosServicePrincipal("nn/nn.ad.acme.fr@AD.ACME.FR");
        c.setKerberosProjection(new KerberosProjection(identity, realm, List.of()));
        return c;
    }

    private static Tenant tenant() {
        Tenant tenant = TemplateModels.tenant();
        tenant.getMetadata().any().remove("metastore-endpoint");
        return tenant;
    }

    private static Job job() {
        Job job = TemplateModels.job(TemplateModels.options("bash"));
        job.setBridgeId(null);
        job.setIdentityId(null);
        job.getOptions().setInstanceType(TemplateModels.INSTANCE_TYPE);
        job.getOptions().setConnections(List.of("dl"));
        job.setLibraries(new ArrayList<>());
        return job;
    }

    @SuppressWarnings("unchecked")
    private static KubernetesJobSchedulerAdapter scheduler(Infrastructure infrastructure, DataConnection connection, LowCodeSecrets secrets) {
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget target, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget target, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget target) {
                return Mono.just(client);
            }
        };
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructureById(any(), eq(infrastructure.getId()))).thenReturn(Mono.just(infrastructure));
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        when(instanceTypes.findInstanceTypes(any())).thenReturn(Flux.fromIterable(TemplateModels.instanceTypes().values()));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        SharedPublicUrlsUtils urls = Mockito.mock(SharedPublicUrlsUtils.class);
        when(urls.getHostFromInfrastructureWithPrefix(anyString(), anyString(), anyString())).thenReturn("run.example");

        DataConnectionManagerInputPort connections = Mockito.mock(DataConnectionManagerInputPort.class);
        when(connections.internalFindConnections(any(), eq("project-id"))).thenReturn(Flux.just(connection));
        ObjectProvider<DataConnectionManagerInputPort> connectionsProvider = Mockito.mock(ObjectProvider.class);
        when(connectionsProvider.getIfAvailable()).thenReturn(connections);
        KerberosConnections kerberos = new KerberosConnections(connectionsProvider, secrets);
        InfrastructureRepositoryAdapter repository = Mockito.mock(InfrastructureRepositoryAdapter.class);
        when(repository.namespaceSharing(any(), any())).thenReturn(Mono.just(graal.systems.system.KerberosClusterSecrets.NamespaceSharing.NONE));
        ObjectProvider<InfrastructureRepositoryAdapter> repositoryProvider = Mockito.mock(ObjectProvider.class);
        when(repositoryProvider.getIfAvailable()).thenReturn(repository);
        kerberos.setInfrastructures(repositoryProvider);
        kerberos.setNamespaces(namespaces);

        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), factory, new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), Mockito.mock(LibraryManagerInputPort.class),
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, Mockito.mock(DeviceManagerInputPort.class), identities, instanceTypes, namespaces, urls,
                Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        scheduler.setKerberosConnections(kerberos);
        scheduler.setDataConnections(connections);
        scheduler.setConnectionsAllowedCidrs("10.0.0.0/8");
        ReflectionTestUtils.setField(scheduler, "authEndpointInternal", "http://keycloak.example");
        ReflectionTestUtils.setField(scheduler, "platformIps", List.of("10.0.0.1"));
        ReflectionTestUtils.setField(scheduler, "ingressNamespace", "ingress");
        ReflectionTestUtils.setField(scheduler, "dockerConfigJson", "");
        scheduler.setApiInternalUrl("http://graal-api.example:8080");
        return scheduler;
    }
}

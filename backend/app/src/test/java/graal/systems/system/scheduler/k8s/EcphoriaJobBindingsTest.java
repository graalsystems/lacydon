package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.BashOptions;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionBindingRules;
import graal.systems.system.ConnectionBindingRules.Kind;
import graal.systems.system.DataConnection;
import graal.systems.system.DataStoreRunAccount;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.port.BucketManagerInputPort;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.DataStoreManagerInputPort;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * La liaison EXPLICITE d'un magasin {@code ecphoria} à un job (ADR 0109 étendue) : les variables rendues, le mode d'accès
 * (le rôle de la liaison : {@code source} lit, {@code destination} écrit), la clé d'administration jamais remise, les
 * refus (droit, autre projet, autre moteur, sans magasin), et l'absence de {@code _SSLROOTCERT} sur une adresse http. Le
 * droit de l'identité sur le magasin se décide dans {@code DataStoreManager#internalRunAccount}
 * ({@code DataStoreManagerTest}) : ici il est doublé, c'est le câblage de la liaison qui est éprouvé.
 */
class EcphoriaJobBindingsTest {

    private static final String PEM = "-----BEGIN CERTIFICATE-----\nZmF1eA==\n-----END CERTIFICATE-----\n";
    private static final String READ_KEY = "cleLectureFactice";
    private static final String WRITE_KEY = "cleEcritureFactice";

    private final Tenant tenant = new Tenant();
    private final DataConnectionManagerInputPort connections = Mockito.mock(DataConnectionManagerInputPort.class);
    private final DataStoreManagerInputPort stores = Mockito.mock(DataStoreManagerInputPort.class);
    private final List<DataConnection> projectConnections = new ArrayList<>();

    {
        this.tenant.setId("t");
        when(this.connections.internalFindConnections(any(), eq("projet"))).thenAnswer(i -> Flux.fromIterable(this.projectConnections));
        when(this.stores.internalRunAccount(any(), eq("ds-e"), eq("identite"), eq(false))).thenReturn(Mono.just(account("http://kb.ns.svc:8432", READ_KEY, PEM)));
        when(this.stores.internalRunAccount(any(), eq("ds-e"), eq("identite"), eq(true))).thenReturn(Mono.just(account("http://kb.ns.svc:8432", WRITE_KEY, PEM)));
    }

    private static DataStoreRunAccount account(String baseUrl, String key, String certificate) {
        return new DataStoreRunAccount("ecphoria", baseUrl, "kb.ns.svc", 8432, "", key, certificate);
    }

    @SuppressWarnings("unchecked")
    private ConnectionBindings resolver() {
        ObjectProvider<DataConnectionManagerInputPort> c = Mockito.mock(ObjectProvider.class);
        when(c.getIfAvailable()).thenReturn(this.connections);
        ObjectProvider<DataWarehouseManagerInputPort> d = Mockito.mock(ObjectProvider.class);
        ObjectProvider<DataStoreManagerInputPort> s = Mockito.mock(ObjectProvider.class);
        when(s.getIfAvailable()).thenReturn(this.stores);
        RbacService rbac = Mockito.mock(RbacService.class);
        SecretManagerInputPort secrets = Mockito.mock(SecretManagerInputPort.class);
        ConnectionBindings bindings = new ConnectionBindings(c, d, new LowCodeSecrets(secrets, rbac, "", null),
                new LowCodeS3Credentials(Mockito.mock(BucketManagerInputPort.class), secrets, rbac, ""), rbac, "");
        bindings.setDataStores(s);
        return bindings;
    }

    private static Job job(ConnectionBinding... bindings) {
        BashOptions options = new BashOptions();
        options.setLines(List.of("true"));
        options.setConnectionBindings(List.of(bindings));
        Job job = new Job();
        job.setId("j");
        job.setProjectId("projet");
        job.setIdentityId("identite");
        job.setOptions(options);
        return job;
    }

    private DataConnection connection(String id, String type, String dataStoreId) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setType(type);
        c.setProjectId("projet");
        c.setDataStoreId(dataStoreId);
        c.setHost("kb.ns.svc");
        c.setPort(8432);
        this.projectConnections.add(c);
        return c;
    }

    private ConnectionBindings.Resolved resolve(Job job) {
        return resolver().resolve(this.tenant, job, new JobRun()).block(Duration.ofSeconds(5));
    }

    private static Map<String, ConnectionBindings.Variable> byName(ConnectionBindings.Resolved r) {
        return r.variables().stream().collect(Collectors.toMap(ConnectionBindings.Variable::name, v -> v));
    }

    @Test
    @DisplayName("source : clé de LECTURE seule ; BASE_URL, TENANT, TYPE, ROLE en clair, API_KEY au Secret du run ; pas de _SSLROOTCERT sur une adresse http ; egress vers le service")
    void readBinding() {
        connection("c-e", "ecphoria", "ds-e");
        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("c-e", "source", "ECPHORIA")));
        Map<String, ConnectionBindings.Variable> v = byName(r);
        assertThat(v).containsOnlyKeys("ECPHORIA_TYPE", "ECPHORIA_ROLE", "ECPHORIA_BASE_URL", "ECPHORIA_API_KEY", "ECPHORIA_TENANT");
        assertThat(v.get("ECPHORIA_BASE_URL").value()).isEqualTo("http://kb.ns.svc:8432");
        assertThat(v.get("ECPHORIA_BASE_URL").kind()).isEqualTo(Kind.PLAIN);
        assertThat(v.get("ECPHORIA_TENANT").value()).isEqualTo("default").isEqualTo(EcphoriaEngine.TENANT);
        assertThat(v.get("ECPHORIA_ROLE").value()).isEqualTo("source");
        assertThat(v.get("ECPHORIA_API_KEY").kind()).isEqualTo(Kind.SECRET);
        assertThat(v.get("ECPHORIA_API_KEY").value()).isEqualTo(READ_KEY);
        assertThat(v).doesNotContainKey("ECPHORIA_SSLROOTCERT");
        assertThat(r.hosts()).containsExactly("kb.ns.svc:8432");
        // La clé n'est que dans le Secret du run, jamais dans le modèle du gabarit du Job.
        assertThat(r.secretData()).containsEntry("binding.ECPHORIA_API_KEY", READ_KEY);
        assertThat(r.model().toString()).doesNotContain(READ_KEY);
        Mockito.verify(this.stores).internalRunAccount(any(), eq("ds-e"), eq("identite"), eq(false));
        Mockito.verify(this.stores, Mockito.never()).internalRunAccount(any(), anyString(), anyString(), eq(true));
    }

    @Test
    @DisplayName("destination : clé d'ÉCRITURE ; la clé de lecture n'est pas remise")
    void writeBinding() {
        connection("c-e", "ecphoria", "ds-e");
        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("c-e", "destination", "ECPHORIA")));
        assertThat(byName(r).get("ECPHORIA_API_KEY").value()).isEqualTo(WRITE_KEY);
        assertThat(r.secretData().values()).doesNotContain(READ_KEY);
        Mockito.verify(this.stores).internalRunAccount(any(), eq("ds-e"), eq("identite"), eq(true));
    }

    @Test
    @DisplayName("la clé d'administration n'est jamais liable : la liaison n'appelle le magasin qu'avec lecture ou écriture, quel que soit le rôle")
    void adminKeyIsNeverBound() {
        connection("c-e", "ecphoria", "ds-e");
        for (String role : List.of("source", "destination")) {
            resolve(job(new ConnectionBinding("c-e", role, "ECPHORIA")));
        }
        Mockito.verify(this.stores, Mockito.times(2)).internalRunAccount(any(), eq("ds-e"), eq("identite"), anyBoolean());
        Mockito.verifyNoMoreInteractions(this.stores);
        // Un rôle « admin » n'existe pas dans la liaison : refusé à la forme.
        assertThatThrownBy(() -> ConnectionBindingRules.validate(List.of(new ConnectionBinding("c-e", "admin", "ECPHORIA"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("JOB_INVALID").hasMessageContaining("source or destination");
    }

    @Test
    @DisplayName("adresse https : _SSLROOTCERT est le certificat du magasin, en fichier monté ; jamais en clair")
    void httpsEndpointCarriesTheCertificate() {
        when(this.stores.internalRunAccount(any(), eq("ds-s"), anyString(), anyBoolean()))
                .thenReturn(Mono.just(account("https://kb.ns.svc:8432", READ_KEY, PEM)));
        connection("c-s", "ecphoria", "ds-s");
        ConnectionBindings.Resolved r = resolve(job(new ConnectionBinding("c-s", "source", "ECPHORIA")));
        ConnectionBindings.Variable cert = byName(r).get("ECPHORIA_SSLROOTCERT");
        assertThat(cert.kind()).isEqualTo(Kind.FILE);
        assertThat((String) ((List<?>) r.model().get("env")).stream().map(Object::toString).collect(Collectors.joining()))
                .contains(ConnectionBindings.MOUNT + "/ECPHORIA_SSLROOTCERT.pem");
        assertThat(r.secretData()).containsEntry("binding.ECPHORIA_SSLROOTCERT", PEM);
    }

    @Test
    @DisplayName("droit refusé (l'identité du job n'a pas /datastore/edit) : l'erreur du magasin est propagée, aucune variable")
    void rightRefusedIsPropagated() {
        when(this.stores.internalRunAccount(any(), eq("ds-e"), eq("identite"), eq(true))).thenReturn(Mono.error(
                graal.systems.system.StandardErrorCodes.JOB_INVALID.wrapAsException("the identity identite of the job needs /datastore/edit")));
        connection("c-e", "ecphoria", "ds-e");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("c-e", "destination", "ECPHORIA"))))
                .hasMessageContaining("JOB_INVALID").hasMessageContaining("/datastore/edit");
        // Et en lecture, avec le droit de lecture seul, la liaison passe.
        assertThat(resolve(job(new ConnectionBinding("c-e", "source", "ECPHORIA"))).variables()).isNotEmpty();
    }

    @Test
    @DisplayName("un projet ne lie pas le magasin d'un autre projet : la connexion n'est pas dans les connexions du projet du job")
    void anotherProjectsStoreIsRefused() {
        DataConnection foreign = connection("c-autre", "ecphoria", "ds-e");
        this.projectConnections.clear();
        foreign.setProjectId("autre");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("c-autre", "source", "ECPHORIA"))))
                .hasMessageContaining("RUN_CONNECTION_INVALID").hasMessageContaining("is not a data connection of project projet");
        Mockito.verifyNoInteractions(this.stores);
    }

    @Test
    @DisplayName("les autres moteurs gérés restent refusés à la liaison explicite ; une connexion ecphoria sans magasin aussi ; le magasin d'un autre moteur derrière une connexion ecphoria aussi")
    void otherEnginesAreStillRefused() {
        for (String type : List.of("qdrant", "neo4j", "milvus", "opensearch")) {
            DataConnection c = connection("c-" + type, type, "ds-x");
            assertThat(ConnectionBindingRules.supports(type)).as(type).isFalse();
            assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding(c.getId(), "source", "P"), c, Map.of()))
                    .hasMessageContaining("JOB_INVALID").hasMessageContaining("http, s3 or ecphoria only");
        }
        assertThat(ConnectionBindingRules.supports("ecphoria")).isTrue();
        DataConnection bare = connection("c-nu", "ecphoria", null);
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, new ConnectionBinding("c-nu", "source", "P"), bare, Map.of()))
                .hasMessageContaining("JOB_INVALID").hasMessageContaining("designates no managed data store");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("c-nu", "source", "ECPHORIA")))).hasMessageContaining("designates no managed data store");
        // Une connexion ecphoria dont le magasin répond comme un autre moteur : refusé, rien n'est remis.
        when(this.stores.internalRunAccount(any(), eq("ds-q"), anyString(), anyBoolean())).thenReturn(Mono.just(
                new DataStoreRunAccount("qdrant", "https://q.ns.svc:6333", "q.ns.svc", 6333, "", "x", PEM)));
        connection("c-q", "ecphoria", "ds-q");
        assertThatThrownBy(() -> resolve(job(new ConnectionBinding("c-q", "source", "ECPHORIA")))).hasMessageContaining("not ecphoria");
    }

    @Test
    @DisplayName("les noms : une variable de la liaison déjà posée par options.env est refusée à l'écriture ; names() liste les six")
    void namesCollideWithUserEnv() {
        DataConnection c = connection("c-e", "ecphoria", "ds-e");
        ConnectionBinding b = new ConnectionBinding("c-e", "source", "ECPHORIA");
        assertThat(ConnectionBindingRules.names("ecphoria", "ECPHORIA")).containsExactlyInAnyOrder("ECPHORIA_TYPE", "ECPHORIA_ROLE",
                "ECPHORIA_BASE_URL", "ECPHORIA_API_KEY", "ECPHORIA_TENANT", "ECPHORIA_SSLROOTCERT");
        ConnectionBindingRules.check(0, b, c, Map.of("AUTRE", "x"));
        assertThatThrownBy(() -> ConnectionBindingRules.check(0, b, c, Map.of("ECPHORIA_API_KEY", "x"))).hasMessageContaining("ECPHORIA_API_KEY");
    }

    @Test
    @DisplayName("jamais vers le cluster d'un device")
    void neverToADevice() {
        connection("c-e", "ecphoria", "ds-e");
        JobRun onDevice = new JobRun();
        onDevice.setDeviceId("device-1");
        assertThatThrownBy(() -> resolver().resolve(this.tenant, job(new ConnectionBinding("c-e", "source", "ECPHORIA")), onDevice).block())
                .hasMessageContaining("device");
    }
}

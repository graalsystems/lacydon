package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.BashOptions;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.ConnectionEgressFlow;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.adapter.DataConnectionRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.ProjectRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code GET /connections/egress-flows} (2026-11-06) : ce que les connexions du locataire ouvrent aux runs, calculé
 * comme au lancement ({@code RunConnections.of}), pour les seuls projets et jobs que l'appelant lit.
 */
class ConnectionEgressManagerTest {

    private final Tenant tenant = new Tenant();
    private ProjectRepositoryAdapter projects;
    private DataConnectionRepositoryAdapter connections;
    private JobRepositoryAdapter jobs;
    private RbacService rbac;
    private ConnectionEgressManager manager;

    /** Projets lus par l'appelant ; jobs qu'il lit. */
    private Set<String> readableProjects = Set.of("p-energie", "p-meteo");
    private Set<String> readableJobs = Set.of("job-export", "job-meteo", "job-secret");

    @BeforeEach
    void before() {
        this.tenant.setId("energie-demo");
        this.projects = Mockito.mock(ProjectRepositoryAdapter.class);
        this.connections = Mockito.mock(DataConnectionRepositoryAdapter.class);
        this.jobs = Mockito.mock(JobRepositoryAdapter.class);
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.hasPermission(ArgumentMatchers.any(), ArgumentMatchers.any(Object.class), ArgumentMatchers.eq(CommonActions.PROJECT_READ)))
                .thenAnswer(a -> Mono.just(this.readableProjects.contains(((Project) a.getArgument(1)).getId())));
        Mockito.when(this.rbac.hasAnyPermissions(ArgumentMatchers.any(), ArgumentMatchers.anyList()))
                .thenAnswer(a -> {
                    List<graal.systems.security.rbac.Scope> scopes = a.getArgument(1);
                    return Mono.just(scopes.stream().anyMatch(s -> this.readableJobs.contains(s.getId())));
                });
        Mockito.when(this.projects.findProjectsWithUserScope(ArgumentMatchers.any())).thenReturn(Flux.just(
                project("p-energie", "Énergie"), project("p-meteo", "Météo"), project("p-rh", "RH")));
        Mockito.when(this.connections.findTenantConnections(ArgumentMatchers.any())).thenReturn(Flux.just(
                pg("c-pg", "p-energie", "base-conso"),
                http("c-api", "p-energie", "api-odre", "https://odre.opendatasoft.com"),
                http("c-svc", "p-energie", "bouchon", "http://mock-api.client-ns.svc:8080"),
                http("c-ip", "p-energie", "api-par-ip", "https://10.0.0.7"),
                s3("c-s3", "p-energie", "lac"),
                http("c-meteo", "p-meteo", "meteo-france", "https://public-api.meteofrance.fr"),
                http("c-rh", "p-rh", "paie", "https://paie.example.com")));
        Mockito.when(this.jobs.findJobsWithUserScope(ArgumentMatchers.any(), ArgumentMatchers.eq(Optional.empty()))).thenReturn(Flux.just(
                job("job-export", "export-hebdo", "p-energie", List.of("c-api"),
                        List.of(new ConnectionBinding("c-pg", ConnectionBinding.SOURCE, "SOURCE_PG"),
                                new ConnectionBinding("c-api", ConnectionBinding.SOURCE, "ODRE"))),
                job("job-meteo", "releves", "p-meteo", List.of("c-meteo"), List.of()),
                // Un job que l'appelant ne lit pas : il n'est pas nommé.
                job("job-cache", "cache", "p-energie", List.of("c-pg"), List.of()),
                // Un job d'un projet non lu : ni lui ni sa connexion n'apparaissent.
                job("job-paie", "paie", "p-rh", List.of("c-rh"), List.of()),
                // Un id de connexion d'un AUTRE projet ne lui ouvre rien (RunConnections.select le refuse au lancement).
                job("job-secret", "intrus", "p-meteo", List.of("c-pg"), List.of())));
        this.manager = new ConnectionEgressManager(this.projects, this.connections, this.jobs, this.rbac);
    }

    private List<ConnectionEgressFlow> flows() {
        return this.manager.findEgressFlows(this.tenant).collectList().block();
    }

    private static ConnectionEgressFlow flow(List<ConnectionEgressFlow> flows, String id) {
        return flows.stream().filter(f -> id.equals(f.connectionId())).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("seules les connexions des projets LUS, triées par projet puis par nom ; une seule lecture des connexions")
    void onlyReadableProjects() {
        List<ConnectionEgressFlow> flows = flows();
        assertThat(flows).extracting(ConnectionEgressFlow::connectionId)
                .containsExactly("c-api", "c-ip", "c-pg", "c-svc", "c-s3", "c-meteo");
        Mockito.verify(this.connections, Mockito.times(1)).findTenantConnections(this.tenant);
        Mockito.verify(this.connections, Mockito.never()).findConnections(ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("destinations : hôte:port d'une base, FQDN:443 d'une API, namespace:port d'un service du cluster, rien pour s3")
    void destinationsAreThoseOfTheRun() {
        List<ConnectionEgressFlow> flows = flows();
        assertThat(flow(flows, "c-pg").destinations()).containsExactly(
                new ConnectionEgressFlow.Destination("host", "pg.energie.example", null, 5432, null));
        assertThat(flow(flows, "c-api").destinations()).containsExactly(
                new ConnectionEgressFlow.Destination("fqdn", "odre.opendatasoft.com", null, 443, null));
        assertThat(flow(flows, "c-svc").destinations()).containsExactly(
                new ConnectionEgressFlow.Destination("cluster", null, "client-ns", 8080, null));
        assertThat(flow(flows, "c-s3").destinations()).isEmpty();
        assertThat(flow(flows, "c-s3").refused()).isNull();
    }

    @Test
    @DisplayName("une connexion qu'aucune règle ne peut ouvrir le dit (le refus du lancement), sans lever")
    void refusedConnectionSaysWhy() {
        ConnectionEgressFlow ip = flow(flows(), "c-ip");
        assertThat(ip.destinations()).isEmpty();
        assertThat(ip.refused()).contains("exact domain name");
    }

    @Test
    @DisplayName("jobs : cités et liés (rôles), seulement ceux que l'appelant lit et du MÊME projet")
    void jobsUsingTheConnection() {
        List<ConnectionEgressFlow> flows = flows();
        assertThat(flow(flows, "c-api").jobs()).containsExactly(
                new ConnectionEgressFlow.JobUse("job-export", "export-hebdo", true, List.of("source")));
        assertThat(flow(flows, "c-pg").jobs()).as("job-cache non lu, job-secret d'un autre projet").containsExactly(
                new ConnectionEgressFlow.JobUse("job-export", "export-hebdo", null, List.of("source")));
        assertThat(flow(flows, "c-meteo").jobs()).extracting(ConnectionEgressFlow.JobUse::jobId).containsExactly("job-meteo");
        assertThat(flow(flows, "c-svc").jobs()).isEmpty();
    }

    @Test
    @DisplayName("aucun projet lu : liste vide, ni connexions ni jobs lus")
    void nothingReadable() {
        this.readableProjects = Set.of();
        assertThat(flows()).isEmpty();
        Mockito.verify(this.connections, Mockito.never()).findTenantConnections(ArgumentMatchers.any());
        Mockito.verify(this.jobs, Mockito.never()).findJobsWithUserScope(ArgumentMatchers.any(), ArgumentMatchers.any(Optional.class));
    }

    @Test
    @DisplayName("citées ou liées : les connexions qu'un job nomme")
    void citedConnections() {
        Job j = job("j", "j", "p", List.of("a"), List.of(new ConnectionBinding("b", "destination", "B")));
        assertThat(ConnectionEgressManager.citedConnections(j)).containsExactly("a", "b");
        assertThat(ConnectionEgressManager.citedConnections(new Job())).isEmpty();
    }

    private static Project project(String id, String name) {
        Project p = new Project();
        p.setId(id);
        p.setName(name);
        return p;
    }

    private static DataConnection base(String id, String project, String name, String type) {
        DataConnection c = new DataConnection();
        c.setId(id);
        c.setProjectId(project);
        c.setName(name);
        c.setType(type);
        return c;
    }

    private static DataConnection pg(String id, String project, String name) {
        DataConnection c = base(id, project, name, "postgresql");
        c.setHost("pg.energie.example");
        c.setPort(5432);
        return c;
    }

    private static DataConnection http(String id, String project, String name, String url) {
        DataConnection c = base(id, project, name, DataConnection.HTTP);
        c.setBaseUrl(url);
        c.setAuthType("none");
        return c;
    }

    private static DataConnection s3(String id, String project, String name) {
        DataConnection c = base(id, project, name, DataConnection.S3);
        c.setBucketId("b-lac");
        return c;
    }

    private static Job job(String id, String name, String project, List<String> cited, List<ConnectionBinding> bindings) {
        Job j = new Job();
        j.setId(id);
        j.setName(name);
        j.setProjectId(project);
        BashOptions options = new BashOptions();
        options.setConnections(cited);
        options.setConnectionBindings(bindings);
        j.setOptions(options);
        return j;
    }
}

package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpServer;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ADR 0117 (#446) : le relais ne laisse JAMAIS partir une purge chez Polaris. Un {@code DROP … PURGE} y part en
 * {@code purgeRequested=false}, la table est relue d'abord (emplacement, métadonnées), et la purge n'est mise en file
 * que si Polaris a accepté le DROP. La règle {@code admins} du locataire refuse en 403, avant Polaris, la purge d'un
 * run dont l'identité n'administre pas le locataire.
 */
class IcebergPolarisRelayPurgeTest {

    private static final String TENANT = "energie-demo";
    private static final String IDENTITY = "8ec9ad4f-2010-4815-bdeb-4a4358850ba9";
    private static final String NS = "t_energie_demo";
    private static final String TABLE_PATH = "/api/catalog/v1/graal/namespaces/" + NS + "/tables/ventes";
    private static final String METADATA = "s3://graal-iceberg/t_energie_demo/ventes/metadata/00003-x.metadata.json";
    private static final String LOCATION = "s3://graal-iceberg/t_energie_demo/ventes";

    record Seen(String method, String uri, String authorization) {
    }

    record Enqueued(String tenantId, String table, String metadataLocation, String location, String requestedBy) {
    }

    private final List<Seen> seen = new CopyOnWriteArrayList<>();
    private final List<Enqueued> enqueued = new CopyOnWriteArrayList<>();
    private volatile int deleteStatus = 204;
    private volatile String policy = null;
    private volatile boolean admin = false;
    private final AtomicReference<Authentication> seenByRbac = new AtomicReference<>();
    private final Authentication runIdentity = new TestingAuthenticationToken("identite-du-run", "x");
    private HttpServer upstream;
    private IcebergOidcIssuer issuer;
    private WebTestClient client;

    @BeforeEach
    void start() throws Exception {
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext("/", exchange -> {
            String uri = exchange.getRequestURI().getRawPath() + (exchange.getRequestURI().getRawQuery() == null ? ""
                    : "?" + exchange.getRequestURI().getRawQuery());
            this.seen.add(new Seen(exchange.getRequestMethod(), uri, exchange.getRequestHeaders().getFirst("Authorization")));
            int status = 404;
            byte[] body = new byte[0];
            if ("GET".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getRawPath().equals(TABLE_PATH)) {
                status = 200;
                body = ("{\"metadata-location\":\"" + METADATA + "\",\"metadata\":{\"format-version\":2,\"location\":\"" + LOCATION
                        + "\"}}").getBytes(StandardCharsets.UTF_8);
            } else if ("DELETE".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getRawPath().equals(TABLE_PATH)) {
                status = this.deleteStatus;
                if (status == 403) {
                    body = "{\"error\":{\"message\":\"no TABLE_DROP\",\"type\":\"ForbiddenException\",\"code\":403}}".getBytes(StandardCharsets.UTF_8);
                }
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        this.upstream.start();
        this.issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();

        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, "http://127.0.0.1:" + this.upstream.getAddress().getPort(),
                "graal", "POLARIS", false, Duration.ofMinutes(5),
                new PolarisSettings.Storage("graal-iceberg", "", "http://rgw:7480", "", "us-east-1", "arn:aws:iam:::role/r", "", "AK", "SK"),
                false, false);
        TenantManagerInputPort tenants = mock(TenantManagerInputPort.class);
        when(tenants.findTenantById(anyString())).thenAnswer(i -> {
            Tenant t = new Tenant();
            t.setId(i.getArgument(0));
            Metadata m = new Metadata();
            if (this.policy != null) {
                m.set(IcebergTablePurges.POLICY_KEY, this.policy);
            }
            t.setMetadata(m);
            return Mono.just(t);
        });
        PolarisCatalog catalog = new PolarisCatalog(settings, this.issuer, new PolarisClient(settings, this.issuer), null, tenants, null);
        catalog.setEngineDirectory((t, dwh) -> Mono.just(0));
        RbacService rbac = mock(RbacService.class);
        when(rbac.hasPermission(any(Tenant.class), any(Scope.class))).thenAnswer(i -> ReactiveSecurityContextHolder.getContext()
                .map(c -> {
                    this.seenByRbac.set(c.getAuthentication());
                    Scope s = i.getArgument(1);
                    return "/tenant/admin".equals(s.getPermission()) && this.admin;
                }));
        IcebergPurgeStore store = new IcebergPurgeStore() {
            @Override
            public Mono<String> enqueue(String tenantId, String table, String metadataLocation, String location, String requestedBy, Instant now) {
                IcebergPolarisRelayPurgeTest.this.enqueued.add(new Enqueued(tenantId, table, metadataLocation, location, requestedBy));
                return Mono.just("p-" + IcebergPolarisRelayPurgeTest.this.enqueued.size());
            }

            @Override
            public Mono<Purge> claim(Instant now, Duration lease) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> renew(String id, Instant now, Duration lease, long deletedObjects) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> complete(String id, Instant now, long deletedObjects, long skippedObjects) {
                return Mono.empty();
            }

            @Override
            public Mono<Void> fail(String id, Instant now, Instant nextAttemptAt, String error, boolean terminal) {
                return Mono.empty();
            }
        };
        IcebergTablePurges purges = new IcebergTablePurges(catalog, store, rbac, IcebergPurgeSettings.defaults());
        RunTokenAuthenticator runTokens = mock(RunTokenAuthenticator.class);
        when(runTokens.authenticateClaims(any())).thenReturn(Mono.just(this.runIdentity));
        IcebergPolarisRelay relay = new IcebergPolarisRelay(catalog, true).withPurges(purges, runTokens, tenants);
        this.client = WebTestClient.bindToRouterFunction(RouterFunctions.route()
                .GET("/autre", r -> ServerResponse.ok().bodyValue("chaine")).build()).webFilter(relay).build();
    }

    @AfterEach
    void stop() {
        this.upstream.stop(0);
    }

    private String runToken() {
        Instant now = Instant.now();
        return this.issuer.mint(IcebergOidcIssuer.subjectOf(TENANT, IDENTITY), IDENTITY, Map.of(
                "graal_tenant", TENANT, "graal_client", IDENTITY, "graal_job", "job-1", "graal_run", "run-1",
                "graal_run_iat", now.getEpochSecond()), now);
    }

    private String engineToken() {
        String subject = IcebergOidcIssuer.subjectOf(TENANT, PolarisCatalog.enginePrincipalId("dwh-1"));
        return this.issuer.mint(subject, subject, Map.of("graal_tenant", TENANT, "graal_engine", "dwh-1", "graal_gen", 0), Instant.now());
    }

    private WebTestClient.ResponseSpec drop(String token, String query) {
        return this.client.delete().uri("/iceberg/" + TENANT + "/polaris/v1/graal/namespaces/" + NS + "/tables/ventes" + query)
                .header("Authorization", "Bearer " + token).exchange();
    }

    private List<Seen> deletes() {
        return this.seen.stream().filter(s -> s.method().equals("DELETE")).toList();
    }

    @Test
    @DisplayName("DROP … PURGE d'un run : la table est relue sous le compte de graal-api, le DROP part SANS purge sous le jeton du run, la purge est en file")
    void aPurgeNeverReachesPolaris() {
        String token = runToken();
        drop(token, "?purgeRequested=true").expectStatus().isNoContent();

        assertThat(this.seen).extracting(Seen::method).containsExactly("GET", "DELETE");
        assertThat(this.seen.get(0).authorization()).as("relu sous le compte d'administration, pas sous le jeton du run")
                .isNotEqualTo("Bearer " + token);
        assertThat(deletes()).singleElement().satisfies(d -> {
            assertThat(d.uri()).isEqualTo(TABLE_PATH + "?purgeRequested=false");
            assertThat(d.authorization()).isEqualTo("Bearer " + token);
        });
        assertThat(this.enqueued).containsExactly(new Enqueued(TENANT, NS + ".ventes", METADATA, LOCATION, "run job-1/run-1 (" + IDENTITY + ")"));
    }

    @Test
    @DisplayName("Polaris refuse le DROP (droit) : sa réponse passe telle quelle, rien n'est mis en file")
    void aRefusedDropIsNotPurged() {
        this.deleteStatus = 403;
        drop(runToken(), "?purgeRequested=true").expectStatus().isForbidden();
        assertThat(deletes()).singleElement().extracting(Seen::uri).isEqualTo(TABLE_PATH + "?purgeRequested=false");
        assertThat(this.enqueued).isEmpty();
    }

    @Test
    @DisplayName("règle « admins » : la purge d'un run qui n'administre pas le locataire est refusée (403) AVANT Polaris ; le DROP simple passe")
    void adminsOnly() {
        this.policy = "admins";
        drop(runToken(), "?purgeRequested=true").expectStatus().isForbidden()
                .expectBody().jsonPath("$.error.type").isEqualTo("ForbiddenException");
        assertThat(this.seen).isEmpty();
        assertThat(this.enqueued).isEmpty();
        assertThat(this.seenByRbac.get()).as("le droit est jugé sous l'identité du RUN").isSameAs(this.runIdentity);

        drop(runToken(), "").expectStatus().isNoContent();
        assertThat(deletes()).singleElement().extracting(Seen::uri).isEqualTo(TABLE_PATH);
        assertThat(this.enqueued).isEmpty();

        this.seen.clear();
        this.admin = true;
        drop(runToken(), "?purgeRequested=true").expectStatus().isNoContent();
        assertThat(deletes()).singleElement().extracting(Seen::uri).isEqualTo(TABLE_PATH + "?purgeRequested=false");
        assertThat(this.enqueued).hasSize(1);
    }

    @Test
    @DisplayName("une règle inconnue vaut « admins » (on ferme)")
    void unknownPolicyCloses() {
        this.policy = "peut-etre";
        drop(runToken(), "?purgeRequested=true").expectStatus().isForbidden();
        assertThat(this.seen).isEmpty();
    }

    @Test
    @DisplayName("le moteur d'un entrepôt dédié (sortie replace composée par graal-api) : purge en file, même sous « admins »")
    void engineDropsAreQueued() {
        this.policy = "admins";
        drop(engineToken(), "?purgeRequested=true").expectStatus().isNoContent();
        assertThat(deletes()).singleElement().extracting(Seen::uri).isEqualTo(TABLE_PATH + "?purgeRequested=false");
        assertThat(this.enqueued).singleElement().extracting(Enqueued::requestedBy).isEqualTo("engine dwh-1");
    }

    @Test
    @DisplayName("purgeRequested en toute casse, parmi d'autres paramètres : réécrit, les autres gardés")
    void anyCase() {
        drop(runToken(), "?a=1&purgeRequested=TRUE&b=2").expectStatus().isNoContent();
        assertThat(deletes()).singleElement().extracting(Seen::uri).isEqualTo(TABLE_PATH + "?a=1&purgeRequested=false&b=2");
        assertThat(this.enqueued).hasSize(1);
        assertThat(IcebergPolarisRelay.purgeRequested("purgeRequested=false")).isFalse();
        assertThat(IcebergPolarisRelay.purgeRequested("xpurgeRequested=true")).isFalse();
        assertThat(IcebergPolarisRelay.purgeRequested("purgeRequested=false&purgeRequested=true")).isTrue();
        assertThat(IcebergPolarisRelay.withoutPurge("purgeRequested=false&purgeRequested=true")).isEqualTo("purgeRequested=false&purgeRequested=false");
    }
}

package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import graal.systems.core.Tenant;
import graal.systems.system.port.TenantManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A deleted tenant leaves the lake: its principals, tables, namespaces and roles in Polaris ({@link FakePolaris}), and one
 * row of the queue for its files. A neighbour whose id only starts like it keeps everything.
 */
class IcebergTenantLakeTest {

    /** {@code acme}, its neighbour {@code acmex}, and {@code acme--eu} whose namespace {@code t_acme__eu} starts like a role of acme. */
    private static final List<String> NEIGHBOURS = List.of("acmex", "acme--eu");

    private FakePolaris polaris;
    private PolarisCatalog catalog;
    private final List<IcebergPurgeStore.Purge> queued = new ArrayList<>();
    private boolean files;
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger("graal.systems.system.iceberg");

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    @BeforeEach
    void start() throws Exception {
        IcebergOidcIssuer issuer = IcebergOidcIssuer.of("http://graal-api-svc.graal.svc/iceberg/oidc",
                IcebergOidcIssuerTest.vaultValue(IcebergOidcIssuerTest.p256()), Duration.ofMinutes(10)).orElseThrow();
        this.polaris = new FakePolaris(issuer);
        PolarisSettings settings = new PolarisSettings(PolarisSettings.Mode.REST, this.polaris.url(), "graal", "POLARIS", false,
                Duration.ofMinutes(5), new PolarisSettings.Storage("graal-iceberg", "", "http://rgw:7480", "http://rgw:7480",
                "us-east-1", "arn:aws:iam:::role/graal-iceberg-tenant", "", "AK", "SK"), false, false);
        this.catalog = new PolarisCatalog(settings, issuer, new PolarisClient(settings, issuer), new PolarisCatalogTest.InMemoryRbac(),
                Mockito.mock(TenantManagerInputPort.class), catalogs());
        this.logs.start();
        this.logger.addAppender(this.logs);
    }

    @AfterEach
    void stop() {
        this.logger.detachAppender(this.logs);
        this.polaris.close();
    }

    private static IcebergCatalogs catalogs() {
        return catalogs("", "");
    }

    private static IcebergCatalogs catalogs(String jdbcUrl, String jdbcUser) {
        return new IcebergCatalogs(new IcebergSettings(jdbcUrl, jdbcUser, "", "graal", "s3://graal-iceberg/", "", "", "us-east-1", "", "", ""));
    }

    private IcebergTenantLake lake() {
        return lake(catalogs());
    }

    private IcebergTenantLake lake(IcebergCatalogs jdbc) {
        IcebergPurgeStore store = Mockito.mock(IcebergPurgeStore.class);
        Mockito.when(store.enqueue(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(call -> {
                    this.queued.add(new IcebergPurgeStore.Purge("p" + this.queued.size(), call.getArgument(0), call.getArgument(1),
                            call.getArgument(2), call.getArgument(3), call.getArgument(4), call.getArgument(5), 0));
                    return Mono.just("p");
                });
        IcebergTablePurger purger = new IcebergTablePurger(IcebergPurgeSettings.defaults(), "graal-iceberg", "", (b, r, d) -> {
            throw new AssertionError("no storage in this test");
        }) {
            @Override
            boolean hasFiles(String tenantId) {
                return IcebergTenantLakeTest.this.files;
            }
        };
        return new IcebergTenantLake(this.catalog, jdbc, store, purger,
                new LakeStorage("graal-iceberg", "", this.catalog.settings().storage()), true);
    }

    /** The namespace, a nested one, tables, a view, a user, an engine and their roles: what a tenant leaves. */
    private void live(String id) {
        Tenant t = tenant(id);
        String ns = this.catalog.namespaceBlocking(id);
        this.polaris.putNamespace(ns + "\u001Fraw", Map.of());
        this.polaris.putNamespace(ns + "\u001Fraw\u001Fdeep", Map.of());
        this.polaris.tables.put(ns + ".orders", "s3://graal-iceberg/" + ns + "/orders/m.json");
        this.polaris.tables.put(ns + ".lines", "s3://graal-iceberg/" + ns + "/lines/m.json");
        this.polaris.tables.put(ns + "\u001Fraw\u001Fdeep.events", "s3://graal-iceberg/" + ns + "/raw/deep/events/m.json");
        this.polaris.views.add(ns + ".v");
        this.catalog.project(t, "alice", Set.of(PolarisCatalog.Right.READ)).block();
        this.catalog.createEnginePrincipal(t, "dw1").block();
    }

    private Map<String, Object> stateOf(String id) {
        String ns = "t_" + id.replace('-', '_');
        Set<String> mine = Set.of(ns + "__read", ns + "__edit", ns + "__delete", ns + "__engine-dw1");
        return Map.of(
                "principals", this.polaris.principals.keySet().stream().filter(p -> p.startsWith(id + "~")).sorted().toList(),
                "namespaces", this.polaris.namespaces.keySet().stream().filter(n -> n.equals(ns) || n.startsWith(ns + "\u001F")).sorted().toList(),
                "tables", this.polaris.tables.keySet().stream().filter(n -> n.startsWith(ns + ".") || n.startsWith(ns + "\u001F")).sorted().toList(),
                "views", this.polaris.views.stream().filter(n -> n.startsWith(ns + ".")).toList(),
                "catalogRoles", this.polaris.catalogRoles.keySet().stream().filter(mine::contains).sorted().toList(),
                "principalRoles", this.polaris.principalRoles.keySet().stream().filter(mine::contains).sorted().toList());
    }

    private static final Map<String, Object> NOTHING = Map.of("principals", List.of(), "namespaces", List.of(),
            "tables", List.of(), "views", List.of(), "catalogRoles", List.of(), "principalRoles", List.of());

    @Test
    @DisplayName("principals, tables, nested namespaces and roles go; the neighbours keep everything")
    void removesTheTenantAndNothingElse() {
        live("acme");
        NEIGHBOURS.forEach(this::live);
        List<Map<String, Object>> before = NEIGHBOURS.stream().map(this::stateOf).toList();

        lake().forget(tenant("acme")).block();

        assertThat(stateOf("acme")).isEqualTo(NOTHING);
        assertThat(NEIGHBOURS.stream().map(this::stateOf).toList()).isEqualTo(before);
        assertThat(this.polaris.principals).containsKey("trino-catalog");
        assertThat(this.polaris.calls).filteredOn(c -> c.startsWith("DELETE") && c.contains("/tables/"))
                .isNotEmpty().allMatch(c -> c.endsWith("purgeRequested=false"));
        // The principals first: a token already issued stops being accepted before anything else goes.
        List<String> deletes = this.polaris.calls.stream().filter(c -> c.startsWith("DELETE " + FakePolaris.M + "/principals/acme%7E")
                || c.startsWith("DELETE " + FakePolaris.C)).toList();
        assertThat(deletes.getFirst()).contains("/principals/acme%7E");
    }

    @Test
    @DisplayName("one row for all the files, with the tenant's prefix and the time of the request")
    void queuesTheFiles() {
        live("acme");
        Instant before = Instant.now();

        lake().forget(tenant("acme")).block();

        assertThat(this.queued).singleElement().satisfies(p -> {
            assertThat(p.tenantId()).isEqualTo("acme");
            assertThat(p.table()).isEqualTo(IcebergPurgeStore.WHOLE_TENANT);
            assertThat(p.location()).isEqualTo("s3://graal-iceberg/t_acme/");
            assertThat(p.requestedAt()).isBetween(before, Instant.now());
        });
    }

    @Test
    @DisplayName("a table that refuses to go does not stop the others, and is named as an error")
    void oneRefusalDoesNotStopTheRest() {
        live("acme");
        this.polaris.refused.add("t_acme.lines");

        lake().forget(tenant("acme")).block();

        assertThat(this.polaris.tables).containsOnlyKeys("t_acme.lines");
        assertThat(this.polaris.namespaces).containsOnlyKeys("t_acme");
        assertThat(this.polaris.principals.keySet()).noneMatch(p -> p.startsWith("acme~"));
        assertThat(this.polaris.catalogRoles.keySet()).noneMatch(r -> r.startsWith("t_acme__"));
        assertThat(this.logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).extracting(ILoggingEvent::getFormattedMessage)
                .anyMatch(m -> m.contains("t_acme.lines") && m.contains("not removed"));
        assertThat(this.polaris.calls).filteredOn(c -> c.startsWith("DELETE") && c.contains("/tables/lines")).hasSize(1);
    }

    @Test
    @DisplayName("a second call, and a tenant that never had a lake: nothing to do, nothing said")
    void nothingToDo() {
        live("acme");
        lake().forget(tenant("acme")).block();
        this.queued.clear();
        this.logs.list.clear();
        int calls = this.polaris.calls.size();

        lake().forget(tenant("acme")).block();
        lake().forget(tenant("never-had-one")).block();

        assertThat(this.queued).isEmpty();
        assertThat(this.polaris.calls.subList(calls, this.polaris.calls.size())).noneMatch(c -> c.startsWith("DELETE"));
        assertThat(this.logs.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.INFO));
    }

    @Test
    @DisplayName("files that no table points to are queued, even when the catalog holds nothing of the tenant")
    void orphanFilesAreQueued() {
        this.files = true;

        lake().forget(tenant("acme")).block();

        assertThat(this.queued).singleElement().extracting(IcebergPurgeStore.Purge::location).isEqualTo("s3://graal-iceberg/t_acme/");
    }

    @Test
    @DisplayName("Polaris does not answer: the files are queued all the same, one error says what remains")
    void polarisDown() {
        live("acme");
        this.polaris.close();
        this.logs.list.clear();

        lake().forget(tenant("acme")).block();

        assertThat(this.queued).hasSize(1);
        assertThat(this.logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString().contains("not removed", "acme~", "t_acme");
    }

    @Test
    @DisplayName("born with Polaris, an installation has the address of a JDBC catalog and no account for it: not asked, no false alarm")
    void noJdbcCatalogWithoutItsAccount() {
        String nobodyThere = "jdbc:postgresql://127.0.0.1:1/iceberg";
        live("acme");
        this.logs.list.clear();

        lake(catalogs(nobodyThere, "")).forget(tenant("acme")).block();

        assertThat(stateOf("acme")).isEqualTo(NOTHING);
        assertThat(this.queued).hasSize(1);
        assertThat(this.logs.list).noneMatch(e -> e.getLevel().isGreaterOrEqual(Level.WARN));

        // With an account there is a JDBC catalog, whose rows may remain: said.
        lake(catalogs(nobodyThere, "trino")).forget(tenant("acme")).block();
        assertThat(this.logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement()
                .extracting(ILoggingEvent::getFormattedMessage).asString().contains("JDBC catalog not removed", "t_acme");
    }

    @Test
    @DisplayName("a tenant created again with the same id gets its namespace and its grants back")
    void cachesForgotten() {
        live("acme");
        lake().forget(tenant("acme")).block();

        live("acme");

        assertThat(this.polaris.namespaces).containsKey("t_acme");
        assertThat(this.polaris.principals.get("acme~alice")).containsExactly("t_acme__read");
        assertThat(this.polaris.principals.get("acme~engine-dw1")).containsExactly("t_acme__engine-dw1");
    }
}

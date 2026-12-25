package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeAccessListener;
import graal.systems.core.extension.LakeAccessPolicy;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTable;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.LakeSession;
import graal.systems.system.LakeSession.Principal;
import graal.systems.system.LakeSession.Use;
import graal.systems.system.adapter.LakeCatalogAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LakeAccessManagerTest {

    private static final TableEngine PEOPLE = new TableEngine("iceberg", "t_1", "people");
    private static final LakeReader READER = new LakeReader("t1", LakeReader.Type.USER, "u1", Set.of("g1"));

    private final Tenant tenant = tenant();
    private final StaticListableBeanFactory modules = new StaticListableBeanFactory();
    private final AtomicReference<LakeTable> asked = new AtomicReference<>();

    /** The catalog knows the table {@code people}, and nothing else. */
    private Mono<LakeTable> known = Mono.just(new LakeTable("table-1", PEOPLE, List.of(
            new LakeColumn("id", "int", null, true, 1),
            new LakeColumn("Email", "string", "pii", true, 2),
            new LakeColumn("salary", "decimal", "confidential", true, 5)), "uuid-1"));

    /** What the catalog says once it has read the table again; {@code null}: it must not be asked to. */
    private Mono<LakeTable> refreshed;

    private final LakeCatalogAdapter catalog = new LakeCatalogAdapter() {
        @Override
        public Mono<LakeTable> describe(Tenant tenant, TableEngine table) {
            return PEOPLE.equals(table) ? LakeAccessManagerTest.this.known : Mono.empty();
        }

        @Override
        public Mono<LakeTable> refresh(Tenant tenant, TableEngine table) {
            return LakeAccessManagerTest.this.refreshed;
        }

        @Override
        public Flux<TableDirectory> sharing(Tenant tenant, TableEngine table, String place) {
            return Flux.error(new AssertionError("only the files of a table have a directory"));
        }

        @Override
        public Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table) {
            return Mono.just("user/u1 client/app".contains(principalType + "/" + principalId) && PEOPLE.equals(table));
        }

        @Override
        public Flux<TableEngine> readableAmong(Tenant tenant, String principalType, String principalId,
                                               java.util.Set<TableEngine> tables) {
            return Flux.fromIterable(tables).filterWhen(table -> mayRead(tenant, principalType, principalId, table));
        }

        @Override
        public Flux<String> groupsOf(Tenant tenant, String userId) {
            return Flux.just("g1", "g2");
        }
    };

    private LakeAccessManager manager() {
        this.modules.addBean("catalog", this.catalog);
        return new LakeAccessManager(this.modules.getBeanProvider(LakeCatalogAdapter.class), this.modules.getBeanProvider(LakeAccessPolicy.class),
                this.modules.getBeanProvider(LakeAccessListener.class));
    }

    private void policy(Mono<LakeRestrictions> answer) {
        this.modules.addBean("policy", (LakeAccessPolicy) (reader, table) -> {
            this.asked.set(table);
            return answer;
        });
    }

    private static Tenant tenant() {
        Tenant tenant = new Tenant();
        tenant.setId("t1");
        return tenant;
    }

    private static Map<String, String> engineColumns() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("id", "integer");
        columns.put("email", "varchar");
        columns.put("salary", "decimal(10,2)");
        columns.put("$partition", "varchar");
        columns.put("$path", "varchar");
        columns.put("$file_modified_time", "timestamp(3) with time zone");
        return columns;
    }

    @Test
    @DisplayName("without a module, nothing is asked and nothing is narrowed")
    void withoutModule() {
        this.known = Mono.error(new AssertionError("the catalog must not be asked"));
        LakeAccessManager manager = manager();

        manager.afterSingletonsInstantiated();
        assertThat(manager.isGoverned()).isFalse();
        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, PEOPLE, engineColumns())).expectNext(LakeRestrictions.NONE).verifyComplete();
        StepVerifier.create(manager.reading(access())).verifyComplete();
    }

    @Test
    @DisplayName("the policy receives the types of the engine and the classifications of the catalog, whatever the case of the names")
    void whatThePolicyReceives() {
        policy(Mono.just(new LakeRestrictions(List.of("id > 0"), Map.of("EMAIL", "'***'"))));
        LakeAccessManager manager = manager();

        assertThat(manager.isGoverned()).isTrue();
        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, PEOPLE, engineColumns())).assertNext(restrictions -> {
            assertThat(restrictions.rowFilters()).containsExactly("id > 0");
            // Keyed by the engine's own name. A partition or a path can hold a masked value: nothing of them comes out.
            assertThat(restrictions.columnMasks()).containsOnly(Map.entry("email", "'***'"),
                    Map.entry("$partition", "CAST(NULL AS varchar)"), Map.entry("$path", "CAST(NULL AS varchar)"));
        }).verifyComplete();
        assertThat(this.asked.get()).isEqualTo(new LakeTable("table-1", PEOPLE, List.of(
                new LakeColumn("id", "integer", null, true, 1),
                new LakeColumn("email", "varchar", "pii", true, 2),
                new LakeColumn("salary", "decimal(10,2)", "confidential", true, 5)), "uuid-1"));
    }

    @Test
    @DisplayName("a table or a column that has just appeared is read again before the policy is asked")
    void readAgain() {
        TableEngine created = new TableEngine("iceberg", "t_1", "created");
        this.refreshed = Mono.just(new LakeTable("table-2", created, List.of(new LakeColumn("id", "int", null, true))));
        policy(Mono.just(LakeRestrictions.NONE));
        LakeAccessManager manager = manager();

        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, created, Map.of("id", "integer"))).expectNextCount(1).verifyComplete();
        assertThat(this.asked.get()).isEqualTo(new LakeTable("table-2", created, List.of(new LakeColumn("id", "integer", null, true))));
        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, created, Map.of())).expectNextCount(1).verifyComplete();
        assertThat(this.asked.get().tableId()).isEqualTo("table-2");

        this.refreshed = Mono.just(new LakeTable("table-1", PEOPLE, List.of(new LakeColumn("id", "int", null, true),
                new LakeColumn("phone", "string", "pii", true))));
        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, PEOPLE, Map.of("phone", "varchar"))).expectNextCount(1).verifyComplete();
        assertThat(this.asked.get().columns()).containsExactly(new LakeColumn("phone", "varchar", "pii", true));
    }

    @Test
    @DisplayName("without an engine, the policy receives every column of the catalog")
    void withoutEngine() {
        policy(Mono.just(new LakeRestrictions(List.of(), Map.of("email", "NULL"))));

        StepVerifier.create(manager().restrictionsOf(this.tenant, READER, PEOPLE, Map.of()))
                .assertNext(restrictions -> assertThat(restrictions.columnMasks()).containsOnly(Map.entry("Email", "NULL")))
                .verifyComplete();
        assertThat(this.asked.get().columns()).extracting(LakeColumn::name).containsExactly("id", "Email", "salary");
    }

    @Test
    @DisplayName("a row filter alone leaves the hidden columns of the visible rows")
    void rowFilterAlone() {
        policy(Mono.just(new LakeRestrictions(List.of("id > 0"), Map.of())));

        StepVerifier.create(manager().restrictionsOf(this.tenant, READER, PEOPLE, engineColumns()))
                .assertNext(restrictions -> assertThat(restrictions.columnMasks()).isEmpty())
                .verifyComplete();
    }

    @Test
    @DisplayName("two columns of the catalog that the engine does not tell apart: both classifications are given")
    void namesThatDifferByCase() {
        this.known = Mono.just(new LakeTable("table-1", PEOPLE, List.of(new LakeColumn("Email", "string", "pii", true),
                new LakeColumn("email", "string", null, true))));
        policy(Mono.just(LakeRestrictions.NONE));

        StepVerifier.create(manager().restrictionsOf(this.tenant, READER, PEOPLE, Map.of("email", "varchar"))).expectNextCount(1).verifyComplete();
        assertThat(this.asked.get().columns()).containsExactly(new LakeColumn("email", "varchar", "pii", true),
                new LakeColumn("email", "varchar", null, true));
    }

    @Test
    @DisplayName("a table or a column the catalog still does not know is presented as such, never as one without classification")
    void unknownTable() {
        this.refreshed = Mono.empty();
        policy(Mono.just(LakeRestrictions.NONE));
        TableEngine other = new TableEngine("iceberg", "t_1", "other");

        StepVerifier.create(manager().restrictionsOf(this.tenant, READER, other, Map.of("id", "integer"))).expectNextCount(1).verifyComplete();
        assertThat(this.asked.get()).isEqualTo(new LakeTable(null, other, List.of(new LakeColumn("id", "integer", null, false))));

        LakeAccessManagerTest test = new LakeAccessManagerTest();
        test.policy(Mono.just(LakeRestrictions.NONE));
        test.refreshed = test.known;
        StepVerifier.create(test.manager().restrictionsOf(this.tenant, READER, PEOPLE, Map.of("a very long name", "varchar")))
                .expectNextCount(1).verifyComplete();
        assertThat(test.asked.get()).isEqualTo(new LakeTable("table-1", PEOPLE,
                List.of(new LakeColumn("a very long name", "varchar", null, false)), "uuid-1"));
    }

    @Test
    @DisplayName("an error, silence or an answer the engine would not apply entirely refuses the read")
    void everythingElseRefuses() {
        for (Mono<LakeRestrictions> answer : List.<Mono<LakeRestrictions>>of(
                Mono.error(new IllegalStateException("the module's database is down")),
                Mono.empty(),
                Mono.just(new LakeRestrictions(List.of(), Map.of("emial", "NULL"))),
                Mono.just(new LakeRestrictions(List.of(), Map.of("email", "NULL", "EMAIL", "'x'"))),
                Mono.just(new LakeRestrictions(List.of(), Map.of("email", " "))),
                Mono.just(new LakeRestrictions(List.of(""), Map.of())))) {
            LakeAccessManagerTest test = new LakeAccessManagerTest();
            test.policy(answer);
            StepVerifier.create(test.manager().restrictionsOf(this.tenant, READER, PEOPLE, engineColumns()))
                    .verifyErrorSatisfies(e -> assertThat(e).isInstanceOf(ServiceUnavailableException.class)
                            .hasMessageNotContaining("database").hasMessageNotContaining("people"));
        }
        LakeAccessManagerTest test = new LakeAccessManagerTest();
        test.policy(Mono.just(LakeRestrictions.NONE));
        test.known = Mono.error(new IllegalStateException("the catalog is down"));
        StepVerifier.create(test.manager().restrictionsOf(this.tenant, READER, PEOPLE, engineColumns())).verifyError(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("an answer that comes too late refuses the read, before the engine stops waiting")
    void lateAnswer() {
        policy(Mono.never());
        LakeAccessManager manager = manager();

        StepVerifier.withVirtualTime(() -> manager.restrictionsOf(this.tenant, READER, PEOPLE, engineColumns()))
                .expectSubscription()
                .expectNoEvent(LakeAccessManager.PATIENCE.minusMillis(1))
                .thenAwait(java.time.Duration.ofMillis(1))
                .verifyError(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("a refusal of the module reaches the reader as the module wrote it")
    void refusalOfTheModule() {
        RuntimeException refusal = SharedErrorCodes.UNAUTHORIZED.wrapAsException("read a table that is not in the catalog yet");
        policy(Mono.error(refusal));

        StepVerifier.create(manager().restrictionsOf(this.tenant, READER, PEOPLE, engineColumns())).verifyErrorMatches(e -> e == refusal);
    }

    @Test
    @DisplayName("a policy without the catalog refuses: it would not know what it is asked about")
    void withoutCatalog() {
        policy(Mono.just(LakeRestrictions.NONE));
        LakeAccessManager manager = new LakeAccessManager(this.modules.getBeanProvider(LakeCatalogAdapter.class),
                this.modules.getBeanProvider(LakeAccessPolicy.class), this.modules.getBeanProvider(LakeAccessListener.class));

        StepVerifier.create(manager.restrictionsOf(this.tenant, READER, PEOPLE, engineColumns())).verifyError(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("two policies stop the startup")
    void twoPolicies() {
        policy(Mono.just(LakeRestrictions.NONE));
        this.modules.addBean("second", (LakeAccessPolicy) (reader, table) -> Mono.just(LakeRestrictions.NONE));

        assertThatThrownBy(() -> manager().afterSingletonsInstantiated()).isInstanceOf(NoUniqueBeanDefinitionException.class);
    }

    @Test
    @DisplayName("the read waits for each listener in turn, and the first refusal stops it")
    void listeners() {
        List<String> told = new ArrayList<>();
        this.modules.addBean("first", (LakeAccessListener) access -> Mono.fromRunnable(() -> told.add("first " + access.queryId())));
        this.modules.addBean("second", (LakeAccessListener) access -> Mono.error(new IllegalStateException("the journal is full")));
        this.modules.addBean("third", (LakeAccessListener) access -> Mono.fromRunnable(() -> told.add("third")));
        LakeAccessManager manager = manager();

        assertThat(manager.isGoverned()).isTrue();
        StepVerifier.create(manager.reading(access())).verifyError(ServiceUnavailableException.class);
        assertThat(told).containsExactly("first q1");
    }

    @Test
    @DisplayName("a listener that never answers refuses the read")
    void silentListener() {
        this.modules.addBean("silent", (LakeAccessListener) access -> Mono.never());
        LakeAccessManager manager = manager();

        StepVerifier.withVirtualTime(() -> manager.reading(access()))
                .thenAwait(LakeAccessManager.PATIENCE)
                .verifyError(ServiceUnavailableException.class);
    }

    @Test
    @DisplayName("who a session stands for: a person with their groups, an identity, a job")
    void readers() {
        LakeAccessManager manager = manager();

        assertThat(manager.readerOf(this.tenant, session(Principal.USER, "u1")).block())
                .isEqualTo(new LakeReader("t1", LakeReader.Type.USER, "u1", Set.of("g1", "g2")));
        // An administrator of the platform is a person like another for a module: nothing is unmasked by default.
        assertThat(manager.readerOf(this.tenant, session(Principal.ADMIN, "a1")).block().type()).isEqualTo(LakeReader.Type.USER);
        assertThat(manager.readerOf(this.tenant, session(Principal.CLIENT, "app")).block())
                .isEqualTo(new LakeReader("t1", LakeReader.Type.CLIENT, "app", Set.of()));
        assertThat(manager.readerOf(this.tenant, session(Principal.SYSTEM, "graal")).block().type()).isEqualTo(LakeReader.Type.CLIENT);
        assertThat(manager.readerOf(this.tenant, session(Principal.JOB, "j1")).block())
                .isEqualTo(new LakeReader("t1", LakeReader.Type.JOB, "j1", Set.of()));
    }

    @Test
    @DisplayName("who may read: the assignments decide for a person and an identity")
    void mayRead() {
        LakeAccessManager manager = manager();
        TableEngine other = new TableEngine("iceberg", "t_1", "other");

        assertThat(manager.mayRead(this.tenant, session(Principal.USER, "u1"), PEOPLE).block()).isTrue();
        assertThat(manager.mayRead(this.tenant, session(Principal.USER, "u1"), other).block()).isFalse();
        assertThat(manager.mayRead(this.tenant, session(Principal.CLIENT, "u1"), PEOPLE).block()).isFalse();
        assertThat(manager.mayRead(this.tenant, session(Principal.CLIENT, "app"), PEOPLE).block()).isTrue();
        for (Principal every : List.of(Principal.ADMIN, Principal.SYSTEM, Principal.JOB)) {
            assertThat(manager.mayRead(this.tenant, session(every, "x"), other).block()).isTrue();
        }
    }

    private static LakeSession session(Principal principal, String id) {
        return new LakeSession(Use.READ, principal, id);
    }

    private static LakeTableAccess access() {
        return new LakeTableAccess(READER, "table-1", PEOPLE, Set.of("id"), LakeTableAccess.Via.ENGINE, LakeRestrictions.NONE, "dw1", "q1", null);
    }

    @Test
    @DisplayName("a list of tables: the rights of a person or a service; every one for an administrator, the platform, a job")
    void readableAmongATableList() {
        TableEngine other = new TableEngine("iceberg", "t_acme", "other");
        java.util.Set<TableEngine> asked = java.util.Set.of(PEOPLE, other);
        assertThat(manager().readableAmong(new Tenant(), LakeSession.parse("lake~user~u1").orElseThrow(), asked).collectList().block())
                .containsExactly(PEOPLE);
        assertThat(manager().readableAmong(new Tenant(), LakeSession.parse("lake~client~nobody").orElseThrow(), asked).collectList().block())
                .isEmpty();
        for (String user : List.of("lake~admin~a", "lake~system~s", "lakew~job~j")) {
            assertThat(manager().readableAmong(new Tenant(), LakeSession.parse(user).orElseThrow(), asked).collectList().block())
                    .as(user).containsExactlyInAnyOrder(PEOPLE, other);
        }
    }

    @Test
    @DisplayName("the whole table: read again from the engine, and refused when nobody has ever known it")
    void theWholeTable() {
        policy(Mono.just(LakeRestrictions.NONE));
        LakeReader reader = new LakeReader("acme", LakeReader.Type.USER, "u1", java.util.Set.of());
        this.refreshed = this.known;
        assertThat(manager().restrictionsOfWholeTable(new Tenant(), reader, PEOPLE).block()).isEqualTo(LakeRestrictions.NONE);
        this.refreshed = Mono.empty();
        assertThatThrownBy(() -> manager().restrictionsOfWholeTable(new Tenant(), reader, PEOPLE).block())
                .isInstanceOf(ServiceUnavailableException.class);
        this.refreshed = Mono.error(new IllegalStateException("the catalog is away"));
        assertThatThrownBy(() -> manager().restrictionsOfWholeTable(new Tenant(), reader, PEOPLE).block())
                .isInstanceOf(ServiceUnavailableException.class);
    }
}

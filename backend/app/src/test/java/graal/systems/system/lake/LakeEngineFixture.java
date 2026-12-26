package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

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
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.domain.LakeAccessManagers;
import graal.systems.system.port.LakeAccessInputPort;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The questions Trino 483 really asked ({@code src/test/resources/lake/golden}), and a lake of one organization: the tables
 * {@code people} and {@code orders} of {@code t_1}. The users {@code u1}, {@code u2} and {@code clear} read both; a policy
 * masks {@code email} and {@code salary} of {@code people} for everyone but {@code clear}, and filters its rows for
 * {@code u1}.
 */
public class LakeEngineFixture {

    public static final ObjectMapper JSON = JsonMapper.builder().build();
    static final TableEngine PEOPLE = new TableEngine("iceberg", "t_1", "people");
    static final TableEngine ORDERS = new TableEngine("iceberg", "t_1", "orders");

    final Tenant tenant = tenant("1");
    public final List<LakeTableAccess> reads = new ArrayList<>();
    final AtomicInteger policyCalls = new AtomicInteger();
    final List<LakeTable> asked = new ArrayList<>();
    /** Columns the engine has that the catalog has not synchronized yet: only a refresh finds them. */
    final Map<TableEngine, List<LakeColumn>> addedSinceSync = new java.util.HashMap<>();
    /** How many times the rights of a list of tables were read. */
    final AtomicInteger listings = new AtomicInteger();
    /** Set to make the module or the catalog fail. */
    RuntimeException policyFails;
    RuntimeException catalogFails;
    RuntimeException listenerFails;

    public static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private static final Map<TableEngine, List<LakeColumn>> COLUMNS = Map.of(
            PEOPLE, List.of(new LakeColumn("id", "int", null, true), new LakeColumn("email", "string", "pii", true),
                    new LakeColumn("country", "string", null, true), new LakeColumn("salary", "decimal", "confidential", true),
                    new LakeColumn("hired", "date", null, true)),
            ORDERS, List.of(new LakeColumn("oid", "int", null, true)),
            // A table of many rows, for the pages of the SQL endpoint.
            new TableEngine("iceberg", "t_1", "big"), List.of(new LakeColumn("n", "int", null, true)),
            // The table of the same name of another organization.
            new TableEngine("iceberg", "t_2", "people"), List.of(new LakeColumn("id", "int", null, true)));

    private final LakeCatalogAdapter catalog = new LakeCatalogAdapter() {
        @Override
        public Mono<LakeTable> describe(Tenant tenant, TableEngine table) {
            return Mono.defer(() -> LakeEngineFixture.this.catalogFails != null ? Mono.error(LakeEngineFixture.this.catalogFails)
                    : Mono.justOrEmpty(COLUMNS.get(table)).map(c -> new LakeTable("id-" + table.name(), table, c)));
        }

        @Override
        public Mono<LakeTable> refresh(Tenant tenant, TableEngine table) {
            return describe(tenant, table).map(known -> {
                List<LakeColumn> columns = new ArrayList<>(known.columns());
                columns.addAll(LakeEngineFixture.this.addedSinceSync.getOrDefault(table, List.of()));
                return new LakeTable(known.tableId(), table, columns);
            });
        }

        @Override
        public Flux<TableDirectory> sharing(Tenant tenant, TableEngine table, String place) {
            return Flux.error(new AssertionError("the engine asks about tables, never about directories"));
        }

        @Override
        public Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table) {
            return Mono.defer(() -> LakeEngineFixture.this.catalogFails != null ? Mono.error(LakeEngineFixture.this.catalogFails)
                    : Mono.just(List.of("u1", "u2", "clear").contains(principalId) && COLUMNS.containsKey(table)));
        }

        @Override
        public Flux<TableEngine> readableAmong(Tenant tenant, String principalType, String principalId, Set<TableEngine> tables) {
            LakeEngineFixture.this.listings.incrementAndGet();
            return Flux.fromIterable(tables).filterWhen(table -> mayRead(tenant, principalType, principalId, table));
        }

        @Override
        public Flux<String> groupsOf(Tenant tenant, String userId) {
            return Flux.just("g1");
        }
    };

    private final LakeAccessPolicy policy = (LakeReader reader, LakeTable table) -> Mono.defer(() -> {
        this.policyCalls.incrementAndGet();
        this.asked.add(table);
        if (this.policyFails != null) {
            return Mono.error(this.policyFails);
        }
        if ("2".equals(reader.tenantId())) {
            return Mono.just(new LakeRestrictions(List.of("country = 'DE'"), Map.of()));
        }
        if (table.columns().stream().anyMatch(c -> "secret".equals(c.classification())) && !"clear".equals(reader.id())) {
            Map<String, String> hidden = new LinkedHashMap<>();
            table.columns().stream().filter(c -> "secret".equals(c.classification())).forEach(c -> hidden.put(c.name(), "'***'"));
            return Mono.just(new LakeRestrictions(List.of(), hidden));
        }
        if (!"people".equals(table.engine().name()) || "clear".equals(reader.id())) {
            return Mono.just(LakeRestrictions.NONE);
        }
        Map<String, String> masks = new LinkedHashMap<>();
        table.columns().forEach(c -> {
            if ("email".equals(c.name())) {
                masks.put(c.name(), "'***'");
            } else if ("salary".equals(c.name())) {
                masks.put(c.name(), "CAST(NULL AS " + c.type() + ")");
            }
        });
        return Mono.just(new LakeRestrictions("u1".equals(reader.id()) ? List.of("country = 'FR'") : List.of(), masks));
    });

    private final LakeAccessListener listener = access -> Mono.defer(() -> {
        if (this.listenerFails != null) {
            return Mono.error(this.listenerFails);
        }
        this.reads.add(access);
        return Mono.empty();
    });

    /** From now on the catalog answers nothing else. */
    public void failCatalog(RuntimeException why) {
        this.catalogFails = why;
    }

    /** The real manager, with the modules above when {@code governed}. */
    public LakeAccessInputPort port(boolean governed) {
        StaticListableBeanFactory beans = new StaticListableBeanFactory();
        beans.addBean("catalog", this.catalog);
        if (governed) {
            beans.addBean("policy", this.policy);
            beans.addBean("listener", this.listener);
        }
        return LakeAccessManagers.of(beans);
    }

    /** A question as Trino wrote it, asked about {@code user}. */
    static ObjectNode golden(String name, String user) {
        try (InputStream in = LakeEngineFixture.class.getResourceAsStream("/lake/golden/" + name + ".json")) {
            ObjectNode body = (ObjectNode) JSON.readTree(in);
            ((ObjectNode) body.at("/input/context/identity")).put("user", user);
            return body;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A question of the given operation on the given resource, written like the engine's. */
    static ObjectNode question(String user, String operation, String resource) {
        ObjectNode body = golden("allow-ExecuteQuery", user);
        ((ObjectNode) body.at("/input/context")).put("queryId", "q1");
        ObjectNode action = (ObjectNode) body.at("/input/action");
        action.put("operation", operation);
        if (resource != null) {
            action.set("resource", JSON.readTree(resource));
        }
        return body;
    }

    static ObjectNode select(String user, String schema, String table, String... columns) {
        return question(user, "SelectFromColumns", "{\"table\":{\"catalogName\":\"iceberg\",\"schemaName\":\"" + schema
                + "\",\"tableName\":\"" + table + "\",\"columns\":" + JSON.writeValueAsString(columns) + "}}");
    }

    static EngineQuestion parse(JsonNode body) {
        return EngineQuestion.parse(body);
    }
}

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
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.LakeSession;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.IntStream;

/**
 * The answers to the questions the SQL engine of a tenant asks before each read (ADR 0133). The whole table of what is
 * allowed is here; anything it does not name is refused.
 *
 * <p>An error of these methods means "no answer": the caller turns it into a 5xx (an empty list for {@link #batch}). The
 * engine returns EVERY row when the answer to the row filters is an empty object, so no doubt may end in a success.</p>
 */
class LakeDecisions {

    static final String CATALOG = "iceberg";
    static final String INFORMATION_SCHEMA = "information_schema";

    /** The session properties the SQL adapter of graal-api sets; the engine asks for each of them. */
    private static final Set<String> SESSION_PROPERTIES = Set.of("query_max_run_time");

    /** The table procedures of the maintenance, as the engine names them. */
    private static final Set<String> MAINTENANCE_PROCEDURES = Set.of("OPTIMIZE", "EXPIRE_SNAPSHOTS", "REMOVE_ORPHAN_FILES");

    static final String SYSTEM_CATALOG = "system";
    /** What a SQL driver reads to list the catalogs, schemas, tables and columns; the engine filters each list. */
    private static final Map<String, Set<String>> METADATA_VIEWS = Map.of(
            "jdbc", Set.of("attributes", "catalogs", "columns", "procedure_columns", "procedures", "pseudo_columns",
                    "schemas", "super_tables", "super_types", "table_types", "tables", "types", "udts"),
            "metadata", Set.of("catalogs", "table_comments"));

    /** How long the answers of one query are kept; the engine asks them within a few seconds. */
    static final Duration KEPT = Duration.ofSeconds(60);
    private static final int KEPT_ENTRIES = 10_000;

    /** A mask of the column at this position of the question. */
    record Mask(int index, String expression) {
    }

    /**
     * The organization is part of it: the query id and the session user are what an engine says, and the engine of another
     * organization can say the same.
     */
    private record Key(String tenantId, String queryId, String user, TableEngine table) {
    }

    private final LakeAccessInputPort lake;
    private final ExpiringMap<Key, Map.Entry<Map<String, String>, Mono<LakeRestrictions>>> restrictions;
    private final ExpiringMap<Key, Mono<LakeReader>> readers;

    /** The sessions of the lake may read the lists a SQL driver reads (ADR 0139); only with the SQL endpoint. */
    private final boolean metadataViews;

    LakeDecisions(LakeAccessInputPort lake, InstantSource clock) {
        this(lake, clock, false);
    }

    LakeDecisions(LakeAccessInputPort lake, InstantSource clock, boolean metadataViews) {
        this.metadataViews = metadataViews;
        this.lake = lake;
        this.restrictions = new ExpiringMap<>(clock, KEPT, KEPT_ENTRIES);
        this.readers = new ExpiringMap<>(clock, KEPT, KEPT_ENTRIES);
    }

    // ── One decision ───────────────────────────────────────────────────────────────────────────

    /** {@code warehouseId}: the engine that asks, proven by its key. */
    Mono<Boolean> allow(Tenant tenant, String warehouseId, EngineQuestion q) {
        return Mono.defer(() -> {
            LakeCaller caller = LakeCaller.of(q.user());
            if ("ImpersonateUser".equals(q.operation())) {
                return Mono.just(mayBecome(caller, EngineQuestion.text(q.resource().path("user").path("user"))));
            }
            if (caller.kind() == LakeCaller.Kind.OTHER_ACCOUNT) {
                return Mono.just(!namesTheLake(q.resource()) && !namesTheLake(q.filterResources()));
            }
            if (!caller.isSession()) {
                return Mono.just(false);
            }
            return switch (q.operation()) {
                case "ExecuteQuery" -> Mono.just(true);
                case "SetSystemSessionProperty" -> Mono.just(SESSION_PROPERTIES.contains(
                        String.valueOf(EngineQuestion.text(q.resource().path("systemSessionProperty").path("name")))));
                case "SetCatalogSessionProperty" -> Mono.just(caller.session().use() == LakeSession.Use.PLAN
                        && isPlanStatistics(q.resource().path("catalogSessionProperty")));
                case "AccessCatalog" -> Mono.just(isLakeCatalog(q.resource()) || isSystemForMetadata(caller, q.resource()));
                case "ShowSchemas" -> Mono.just(isLakeCatalog(q.resource()));
                case "ShowTables" -> Mono.just(isReadableSchema(tenant, q.resource().path("schema")));
                case "ShowColumns" -> isListed(tenant, caller, q.resource().path("table"));
                case "SelectFromColumns" -> select(tenant, warehouseId, caller, q);
                case "CreateTable", "InsertIntoTable", "DropTable" ->
                        Mono.just(caller.kind() == LakeCaller.Kind.JOB_WRITER && isTenantBaseTable(tenant, q.resource().path("table")));
                case "ExecuteTableProcedure" -> Mono.just(caller.kind() == LakeCaller.Kind.MAINTENANCE
                        && isTenantBaseTable(tenant, q.resource().path("table"))
                        && MAINTENANCE_PROCEDURES.contains(String.valueOf(EngineQuestion.text(q.resource().path("function").path("functionName")))
                        .toUpperCase(Locale.ROOT)));
                // A view that runs as its owner: whoever can write a view chooses that owner. Never to be made a select.
                case "CreateViewWithSelectFromColumns" -> Mono.just(false);
                default -> Mono.just(false);
            };
        });
    }

    /** The only door from an account to a session: the reader reads, the writer writes. */
    private static boolean mayBecome(LakeCaller caller, String target) {
        if (target == null) {
            return false;
        }
        LakeCaller wanted = LakeCaller.of(target);
        if (!wanted.isSession()) {
            return false;
        }
        boolean writes = wanted.session().use() == LakeSession.Use.WRITE;
        return writes ? caller.kind() == LakeCaller.Kind.WRITER_ACCOUNT : caller.kind() == LakeCaller.Kind.READER_ACCOUNT;
    }

    private Mono<Boolean> select(Tenant tenant, String warehouseId, LakeCaller caller, EngineQuestion q) {
        JsonNode resource = q.resource().path("table");
        String schema = EngineQuestion.text(resource.path("schemaName"));
        String name = EngineQuestion.text(resource.path("tableName"));
        if (isMetadataView(caller, resource) && resource.path("columns").isArray()) {
            return Mono.just(true);
        }
        if (!isLakeCatalogOf(resource) || schema == null || name == null || !resource.path("columns").isArray()) {
            return Mono.just(false);
        }
        // Its rows describe other tables, and the engine filters them with the batch decisions.
        if (INFORMATION_SCHEMA.equals(schema)) {
            return Mono.just(true);
        }
        if (!schema.equals(TenantSchemas.of(tenant))) {
            return Mono.just(false);
        }
        Set<String> columns = new java.util.LinkedHashSet<>();
        for (JsonNode column : resource.path("columns")) {
            String c = EngineQuestion.text(column);
            if (c == null) {
                return Mono.just(false);
            }
            columns.add(c);
        }
        // "t$files", "t$partitions"…: they tell the values of the whole table, hence of the base table as it is.
        int dollar = name.indexOf('$');
        boolean metadata = dollar >= 0;
        if (dollar == 0) {
            return Mono.just(false);
        }
        TableEngine table = new TableEngine(CATALOG, schema, metadata ? name.substring(0, dollar) : name);
        return this.lake.mayRead(tenant, caller.session(), table).flatMap(may -> {
            if (!may) {
                return Mono.just(false);
            }
            if (caller.isPlatform() || !this.lake.isGoverned()) {
                return Mono.just(true);
            }
            if (metadata) {
                // Its rows bound the values of every column, those of the table as the engine has it now.
                return reader(tenant, caller, q.queryId(), table)
                        .flatMap(reader -> this.lake.restrictionsOfWholeTable(tenant, reader, table))
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                        .flatMap(r -> !r.isEmpty() ? Mono.just(false)
                                : record(tenant, warehouseId, caller, q.queryId(), table, Set.of(), LakeRestrictions.NONE));
            }
            if (caller.isJob()) {
                // A job is not masked: it is refused what it may not see as it is. The columns it names are judged too:
                // one added since the last synchronization is in no list of the catalog.
                return reader(tenant, caller, q.queryId(), table)
                        .flatMap(reader -> this.lake.restrictionsNaming(tenant, reader, table, columns))
                        .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                        .flatMap(r -> refusesJob(r, columns)
                                ? Mono.just(false)
                                : record(tenant, warehouseId, caller, q.queryId(), table, columns, LakeRestrictions.NONE));
            }
            return restrictions(tenant, caller, q.queryId(), table, null)
                    .flatMap(r -> record(tenant, warehouseId, caller, q.queryId(), table, columns, r));
        });
    }

    /** A row filter, a mask on a column read, or a partition or path of a table that has a masked column. */
    static boolean refusesJob(LakeRestrictions restrictions, Set<String> columns) {
        if (!restrictions.rowFilters().isEmpty()) {
            return true;
        }
        return !restrictions.columnMasks().isEmpty() && columns.stream().anyMatch(c ->
                (c.startsWith("$") && !"$file_modified_time".equals(c))
                        || restrictions.columnMasks().keySet().stream().anyMatch(c::equalsIgnoreCase));
    }

    /** True once every listener has accepted the read. */
    private Mono<Boolean> record(Tenant tenant, String warehouseId, LakeCaller caller, String queryId, TableEngine table,
                                 Set<String> columns, LakeRestrictions applied) {
        if (!caller.isRecorded()) {
            return Mono.just(true);
        }
        return reader(tenant, caller, queryId, table)
                .flatMap(reader -> this.lake.tableIdOf(tenant, table)
                        .map(java.util.Optional::of)
                        .defaultIfEmpty(java.util.Optional.empty())
                        .flatMap(id -> this.lake.reading(new LakeTableAccess(reader, id.orElse(null), table, columns,
                                LakeTableAccess.Via.ENGINE, applied, warehouseId, queryId, null)).thenReturn(true)));
    }

    // ── Filtering a list ───────────────────────────────────────────────────────────────────────

    /** The positions, in the question, of what the caller may see. */
    Mono<List<Integer>> batch(Tenant tenant, EngineQuestion q) {
        return Mono.defer(() -> {
            LakeCaller caller = LakeCaller.of(q.user());
            JsonNode items = q.filterResources();
            if (!items.isArray()) {
                return Mono.error(new IllegalArgumentException("nothing to filter"));
            }
            if (caller.kind() == LakeCaller.Kind.OTHER_ACCOUNT) {
                List<Integer> out = new ArrayList<>();
                for (int i = 0; i < items.size(); i++) {
                    if (!namesTheLake(items.get(i))) {
                        out.add(i);
                    }
                }
                return Mono.just(out);
            }
            if (!caller.isSession()) {
                return Mono.just(List.<Integer>of());
            }
            // One element, whose columns are what is filtered: the positions are in that list.
            if ("FilterColumns".equals(q.operation())) {
                if (items.size() != 1 || !items.get(0).path("table").path("columns").isArray()) {
                    return Mono.error(new IllegalArgumentException("not one table and its columns"));
                }
                int columns = items.get(0).path("table").path("columns").size();
                return isListed(tenant, caller, items.get(0).path("table"))
                        .map(may -> may ? IntStream.range(0, columns).boxed().toList() : List.<Integer>of());
            }
            return switch (q.operation()) {
                case "FilterCatalogs" -> Mono.just(positions(items, item -> isLakeCatalog(item)));
                case "FilterSchemas" -> Mono.just(positions(items, item -> isReadableSchema(tenant, item.path("schema"))));
                case "FilterTables" -> listedTables(tenant, caller, items);
                default -> Mono.just(List.<Integer>of());
            };
        });
    }

    private static List<Integer> positions(JsonNode items, Predicate<JsonNode> kept) {
        return IntStream.range(0, items.size()).filter(i -> kept.test(items.get(i))).boxed().toList();
    }

    /**
     * One question, one reading of the rights: a schema holds thousands of tables, and an engine that waits more than a
     * few seconds lists none.
     */
    private Mono<List<Integer>> listedTables(Tenant tenant, LakeCaller caller, JsonNode items) {
        Set<TableEngine> asked = new java.util.LinkedHashSet<>();
        items.forEach(item -> baseTable(tenant, item.path("table")).ifPresent(asked::add));
        Mono<Set<TableEngine>> readable = asked.isEmpty() ? Mono.just(Set.of())
                : this.lake.readableAmong(tenant, caller.session(), asked).collect(java.util.stream.Collectors.toSet());
        return readable.map(tables -> positions(items, item -> {
            JsonNode table = item.path("table");
            return isLakeInformationSchema(table) || baseTable(tenant, table).filter(tables::contains).isPresent();
        }));
    }

    private static boolean isLakeInformationSchema(JsonNode table) {
        return isLakeCatalogOf(table) && INFORMATION_SCHEMA.equals(EngineQuestion.text(table.path("schemaName")))
                && EngineQuestion.text(table.path("tableName")) != null;
    }

    /** The table of the tenant a resource names; empty for anything else, a metadata table included. */
    private static java.util.Optional<TableEngine> baseTable(Tenant tenant, JsonNode table) {
        return isTenantBaseTable(tenant, table)
                ? java.util.Optional.of(new TableEngine(CATALOG, TenantSchemas.of(tenant), EngineQuestion.text(table.path("tableName"))))
                : java.util.Optional.empty();
    }

    /** May the caller know of this table and of its columns? */
    private Mono<Boolean> isListed(Tenant tenant, LakeCaller caller, JsonNode resource) {
        if (isLakeInformationSchema(resource)) {
            return Mono.just(true);
        }
        return baseTable(tenant, resource).map(table -> this.lake.mayRead(tenant, caller.session(), table))
                .orElseGet(() -> Mono.just(false));
    }

    // ── What is visible of a table ─────────────────────────────────────────────────────────────

    /** The row filters of one table; an empty list says "every row". */
    Mono<List<String>> rowFilters(Tenant tenant, EngineQuestion q) {
        return Mono.defer(() -> {
            LakeCaller caller = LakeCaller.of(q.user());
            if (!"GetRowFilters".equals(q.operation())) {
                return Mono.error(new IllegalArgumentException("not a question about rows"));
            }
            JsonNode resource = q.resource().path("table");
            return restricted(tenant, caller, resource)
                    .map(table -> restrictions(tenant, caller, q.queryId(), table, null).map(r -> r.rowFilters()))
                    .orElseGet(() -> Mono.just(List.of()));
        });
    }

    /** The masks of the columns of the question; an empty list says "every column as it is". */
    Mono<List<Mask>> columnMasks(Tenant tenant, EngineQuestion q) {
        return Mono.defer(() -> {
            LakeCaller caller = LakeCaller.of(q.user());
            JsonNode items = q.filterResources();
            if (!"GetColumnMask".equals(q.operation()) || !items.isArray()) {
                return Mono.error(new IllegalArgumentException("not a question about columns"));
            }
            Map<TableEngine, Map<String, String>> columns = new LinkedHashMap<>();
            Map<TableEngine, List<Map.Entry<Integer, String>>> positions = new LinkedHashMap<>();
            for (int i = 0; i < items.size(); i++) {
                JsonNode column = items.get(i).path("column");
                var table = restricted(tenant, caller, column);
                if (table.isEmpty()) {
                    continue;
                }
                String name = EngineQuestion.text(column.path("columnName"));
                String type = EngineQuestion.text(column.path("columnType"));
                if (name == null || type == null) {
                    return Mono.error(new IllegalArgumentException("a column without a name or a type"));
                }
                columns.computeIfAbsent(table.get(), t -> new LinkedHashMap<>()).put(name, type);
                positions.computeIfAbsent(table.get(), t -> new ArrayList<>()).add(Map.entry(i, name));
            }
            return Flux.fromIterable(columns.entrySet())
                    .concatMap(e -> restrictions(tenant, caller, q.queryId(), e.getKey(), e.getValue())
                            .flatMapMany(r -> {
                                List<Mask> masks = new ArrayList<>();
                                Set<String> applied = new java.util.HashSet<>();
                                positions.get(e.getKey()).forEach(position -> {
                                    String expression = r.columnMasks().get(position.getValue());
                                    if (expression != null) {
                                        masks.add(new Mask(position.getKey(), expression));
                                        applied.add(position.getValue());
                                    }
                                });
                                // A mask that finds no column would leave the values in clear.
                                return applied.containsAll(r.columnMasks().keySet()) ? Flux.fromIterable(masks)
                                        : Flux.error(new IllegalStateException("a mask on a column the engine did not name"));
                            }))
                    .collectList();
        });
    }

    /**
     * The table of the tenant whose masks and filters apply to this caller. Empty: there is nothing to apply, for sure.
     * Throws when the answer is not known to be "nothing".
     */
    private java.util.Optional<TableEngine> restricted(Tenant tenant, LakeCaller caller, JsonNode resource) {
        String catalog = EngineQuestion.text(resource.path("catalogName"));
        String schema = EngineQuestion.text(resource.path("schemaName"));
        String name = EngineQuestion.text(resource.path("tableName"));
        if (catalog == null || schema == null || name == null) {
            throw new IllegalArgumentException("not a table");
        }
        if (caller.kind() == LakeCaller.Kind.OTHER_ACCOUNT && !CATALOG.equals(catalog)) {
            return java.util.Optional.empty();
        }
        if (!caller.isSession()) {
            throw new IllegalStateException("this account reads nothing of the lake");
        }
        // Another catalog: AccessCatalog is refused to the session. information_schema: filtered by the batch decisions.
        if (!CATALOG.equals(catalog) || INFORMATION_SCHEMA.equals(schema)) {
            return java.util.Optional.empty();
        }
        if (!schema.equals(TenantSchemas.of(tenant))) {
            throw new IllegalStateException("not a schema of this organization");
        }
        // Jobs and the platform are never masked: a job is judged at SelectFromColumns. A metadata table (name$…) is
        // only read when its base table has no restriction, judged there too.
        if (caller.isJob() || caller.isPlatform() || name.indexOf('$') >= 0 || !this.lake.isGoverned()) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(new TableEngine(CATALOG, schema, name));
    }

    /**
     * {@code engineColumns}: the columns and types the engine names, or {@code null} when the question has none; what was
     * computed for the same query and table is then reused.
     */
    private Mono<LakeRestrictions> restrictions(Tenant tenant, LakeCaller caller, String queryId, TableEngine table,
                                                Map<String, String> engineColumns) {
        if (queryId == null) {
            return Mono.error(new IllegalArgumentException("a read without a query"));
        }
        Key key = new Key(tenant.getId(), queryId, caller.session().user(), table);
        var kept = this.restrictions.get(key);
        if (kept != null && (engineColumns == null || engineColumns.equals(kept.getKey()))) {
            return kept.getValue();
        }
        Map<String, String> asked = engineColumns == null ? Map.of() : engineColumns;
        Mono<LakeRestrictions> computed = reader(tenant, caller, queryId, table)
                .flatMap(reader -> this.lake.restrictionsOf(tenant, reader, table, asked))
                .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                .cache(value -> KEPT, error -> Duration.ZERO, () -> Duration.ZERO);
        this.restrictions.put(key, Map.entry(asked, computed));
        return computed;
    }

    private Mono<LakeReader> reader(Tenant tenant, LakeCaller caller, String queryId, TableEngine table) {
        // Per query: the groups of a person are read once for it.
        if (queryId == null) {
            return Mono.error(new IllegalArgumentException("a read without a query"));
        }
        Key key = new Key(tenant.getId(), queryId, caller.session().user(), null);
        Mono<LakeReader> kept = this.readers.get(key);
        if (kept == null) {
            kept = this.lake.readerOf(tenant, caller.session())
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("no reader")))
                    .cache(value -> KEPT, error -> Duration.ZERO, () -> Duration.ZERO);
            this.readers.put(key, kept);
        }
        return kept;
    }

    // ── Names ──────────────────────────────────────────────────────────────────────────────────

    private static boolean isLakeCatalog(JsonNode resource) {
        return CATALOG.equals(EngineQuestion.text(resource.path("catalog").path("name")));
    }

    /** The one property of the catalog that a session sets: see {@link LakeSession#PLAN_STATISTICS}. */
    private static boolean isPlanStatistics(JsonNode property) {
        return LakeSession.PLAN_STATISTICS.equals(EngineQuestion.text(property.path("catalogName")) + "."
                + EngineQuestion.text(property.path("propertyName")));
    }

    /** For a reading or planning session only: a job writes, it lists nothing. */
    private boolean isSystemForMetadata(LakeCaller caller, JsonNode resource) {
        return this.metadataViews && caller.kind() == LakeCaller.Kind.READER
                && SYSTEM_CATALOG.equals(EngineQuestion.text(resource.path("catalog").path("name")));
    }

    private boolean isMetadataView(LakeCaller caller, JsonNode table) {
        String schema = EngineQuestion.text(table.path("schemaName"));
        String name = EngineQuestion.text(table.path("tableName"));
        return this.metadataViews && caller.kind() == LakeCaller.Kind.READER && schema != null && name != null
                && SYSTEM_CATALOG.equals(EngineQuestion.text(table.path("catalogName")))
                && METADATA_VIEWS.getOrDefault(schema, Set.of()).contains(name);
    }

    private static boolean isLakeCatalogOf(JsonNode resource) {
        return CATALOG.equals(EngineQuestion.text(resource.path("catalogName")));
    }

    private boolean isReadableSchema(Tenant tenant, JsonNode schema) {
        String name = EngineQuestion.text(schema.path("schemaName"));
        return isLakeCatalogOf(schema) && (TenantSchemas.of(tenant).equals(name) || INFORMATION_SCHEMA.equals(name));
    }

    private static boolean isTenantBaseTable(Tenant tenant, JsonNode table) {
        String name = EngineQuestion.text(table.path("tableName"));
        return isLakeCatalogOf(table) && TenantSchemas.of(tenant).equals(EngineQuestion.text(table.path("schemaName")))
                && name != null && name.indexOf('$') < 0;
    }

    /** Does the resource, anywhere in it, name the catalog of the lake? */
    static boolean namesTheLake(JsonNode node) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> e : node.properties()) {
                boolean names = switch (e.getKey()) {
                    case "catalogName" -> CATALOG.equals(EngineQuestion.text(e.getValue()));
                    case "catalog" -> CATALOG.equals(EngineQuestion.text(e.getValue().path("name")));
                    default -> false;
                };
                if (names || namesTheLake(e.getValue())) {
                    return true;
                }
            }
            return false;
        }
        for (JsonNode child : node) {
            if (namesTheLake(child)) {
                return true;
            }
        }
        return false;
    }
}

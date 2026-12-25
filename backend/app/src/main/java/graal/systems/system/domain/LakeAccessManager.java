package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeAccessListener;
import graal.systems.core.extension.LakeAccessPolicy;
import graal.systems.core.extension.LakeColumn;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTable;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.LakeSession;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

/**
 * Puts the questions of the engine and of the file catalog to the add-on modules (ADR 0133): what the platform knows of the
 * reader and of the table goes in, SQL expressions come out, or a refusal.
 *
 * <p>Everything that is not a clear answer refuses the read: an error, silence, a delay, a mask on a column the table does
 * not have. A module is looked up at each call, never kept: its beans may themselves need the catalog.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LakeAccessManager implements LakeAccessInputPort, SmartInitializingSingleton {

    /** For one question. The engine stops waiting after about ten seconds. */
    static final Duration PATIENCE = Duration.ofSeconds(5);

    /** The hidden columns of an Iceberg table that tell nothing about its values; a partition and a path do. */
    private static final Set<String> HARMLESS_HIDDEN_COLUMNS = Set.of("$file_modified_time");

    private final ObjectProvider<LakeCatalogAdapter> catalog;
    private final ObjectProvider<LakeAccessPolicy> policy;
    private final ObjectProvider<LakeAccessListener> listeners;

    /** Two policies: which one would decide? The startup fails here rather than each read later. */
    @Override
    public void afterSingletonsInstantiated() {
        this.policy.getIfAvailable();
    }

    @Override
    public boolean isGoverned() {
        return this.policy.getIfAvailable() != null || this.listeners.stream().findAny().isPresent();
    }

    @Override
    public Mono<LakeReader> readerOf(Tenant tenant, LakeSession session) {
        return switch (session.principal()) {
            case USER, ADMIN -> Mono.defer(() -> this.catalog.getObject().groupsOf(tenant, session.id()).collectList())
                    .map(groups -> new LakeReader(tenant.getId(), LakeReader.Type.USER, session.id(), Set.copyOf(groups)));
            case CLIENT, SYSTEM -> Mono.just(new LakeReader(tenant.getId(), LakeReader.Type.CLIENT, session.id(), Set.of()));
            case JOB -> Mono.just(new LakeReader(tenant.getId(), LakeReader.Type.JOB, session.id(), Set.of()));
        };
    }

    @Override
    public Mono<Boolean> mayRead(Tenant tenant, LakeSession session, TableEngine table) {
        return switch (session.principal()) {
            case USER -> mayRead(tenant, "user", session.id(), table);
            case CLIENT -> mayRead(tenant, "client", session.id(), table);
            // Every right for the first two; the right to read the lake was checked when the job was defined and launched.
            case ADMIN, SYSTEM, JOB -> Mono.just(true);
        };
    }

    private Mono<Boolean> mayRead(Tenant tenant, String principalType, String principalId, TableEngine table) {
        return Mono.defer(() -> this.catalog.getObject().mayRead(tenant, principalType, principalId, table)).defaultIfEmpty(false);
    }

    @Override
    public Flux<TableEngine> readableAmong(Tenant tenant, LakeSession session, Set<TableEngine> tables) {
        return switch (session.principal()) {
            case USER -> readableAmong(tenant, "user", session.id(), tables);
            case CLIENT -> readableAmong(tenant, "client", session.id(), tables);
            case ADMIN, SYSTEM, JOB -> Flux.fromIterable(tables);
        };
    }

    private Flux<TableEngine> readableAmong(Tenant tenant, String principalType, String principalId, Set<TableEngine> tables) {
        return Flux.defer(() -> this.catalog.getObject().readableAmong(tenant, principalType, principalId, tables));
    }

    @Override
    public Mono<LakeRestrictions> restrictionsOfWholeTable(Tenant tenant, LakeReader reader, TableEngine table) {
        return Mono.defer(() -> {
                    LakeAccessPolicy decides = this.policy.getIfAvailable();
                    if (decides == null) {
                        return Mono.just(LakeRestrictions.NONE);
                    }
                    return Mono.defer(() -> this.catalog.getObject().refresh(tenant, table))
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("the table is not known")))
                            .flatMap(known -> decides.restrictionsOf(reader, known)
                                    .map(answer -> checked(answer, known, Map.of())))
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                            .timeout(PATIENCE);
                })
                .onErrorMap(e -> refusal("what is visible of", reader, table, e));
    }

    @Override
    public Mono<LakeRestrictions> restrictionsOf(Tenant tenant, LakeReader reader, TableEngine table, Map<String, String> engineColumns) {
        return Mono.defer(() -> {
                    LakeAccessPolicy decides = this.policy.getIfAvailable();
                    if (decides == null) {
                        return Mono.just(LakeRestrictions.NONE);
                    }
                    return described(tenant, table, known -> asked(known, engineColumns))
                            .flatMap(asked -> decides.restrictionsOf(reader, asked)
                                    .map(answer -> checked(answer, asked, engineColumns)))
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                            .timeout(PATIENCE);
                })
                .onErrorMap(e -> refusal("what is visible of", reader, table, e));
    }

    @Override
    public Mono<LakeRestrictions> restrictionsNaming(Tenant tenant, LakeReader reader, TableEngine table, Set<String> columns) {
        return Mono.defer(() -> {
                    LakeAccessPolicy decides = this.policy.getIfAvailable();
                    if (decides == null) {
                        return Mono.just(LakeRestrictions.NONE);
                    }
                    return described(tenant, table, known -> naming(known, columns))
                            .flatMap(asked -> decides.restrictionsOf(reader, asked)
                                    .map(answer -> checked(answer, asked, Map.of())))
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer")))
                            .timeout(PATIENCE);
                })
                .onErrorMap(e -> refusal("what is visible of", reader, table, e));
    }

    @Override
    public Mono<String> tableIdOf(Tenant tenant, TableEngine table) {
        return Mono.defer(() -> this.catalog.getObject().describe(tenant, table)).mapNotNull(LakeTable::tableId);
    }

    @Override
    public Mono<Void> reading(LakeTableAccess access) {
        return Flux.fromStream(this.listeners::orderedStream)
                .concatMap(listener -> Mono.defer(() -> listener.beforeAccess(access)).timeout(PATIENCE))
                .then()
                .onErrorMap(e -> refusal("the record of a read of", access.reader(), access.table(), e));
    }

    /** What the catalog says; read again once when it has not heard of the table or of one of its columns. */
    private Mono<LakeTable> described(Tenant tenant, TableEngine table, UnaryOperator<LakeTable> asking) {
        LakeCatalogAdapter knows = this.catalog.getObject();
        LakeTable unknown = new LakeTable(null, table, List.of());
        return knows.describe(tenant, table).defaultIfEmpty(unknown)
                .map(asking)
                .flatMap(asked -> asked.tableId() != null && asked.columns().stream().allMatch(LakeColumn::catalogued) ? Mono.just(asked)
                        : knows.refresh(tenant, table).defaultIfEmpty(unknown).map(asking));
    }

    /** Every column of the catalog, and those named that it does not know. */
    private static LakeTable naming(LakeTable known, Set<String> names) {
        List<LakeColumn> columns = new ArrayList<>(known.columns());
        names.stream().filter(name -> !isHidden(name))
                .filter(name -> known.columns().stream().noneMatch(c -> c.name().equalsIgnoreCase(name)))
                .forEach(name -> columns.add(new LakeColumn(name, null, null, false)));
        return new LakeTable(known.tableId(), known.engine(), columns, known.uuid());
    }

    /** The columns of the engine, with its types and the classifications of the catalog. */
    private static LakeTable asked(LakeTable known, Map<String, String> engineColumns) {
        if (engineColumns.isEmpty()) {
            return known;
        }
        List<LakeColumn> columns = new ArrayList<>();
        engineColumns.forEach((name, type) -> {
            if (isHidden(name)) {
                return;
            }
            // Several when two names of the catalog only differ by their case: the engine does not tell them apart.
            List<LakeColumn> same = known.columns().stream().filter(c -> c.name().equalsIgnoreCase(name)).toList();
            if (same.isEmpty()) {
                columns.add(new LakeColumn(name, type, null, false));
            }
            same.stream().map(c -> new LakeColumn(name, type, c.classification(), c.catalogued(), c.fieldId())).distinct().forEach(columns::add);
        });
        return new LakeTable(known.tableId(), known.engine(), columns, known.uuid());
    }

    /** The answer of the policy, once sure that the engine will apply all of it. */
    private static LakeRestrictions checked(LakeRestrictions answer, LakeTable table, Map<String, String> engineColumns) {
        Map<String, String> masks = new LinkedHashMap<>();
        answer.columnMasks().forEach((name, expression) -> {
            // The engine ignores a mask whose column it does not find: the values would come out as they are.
            String column = table.columns().stream().map(LakeColumn::name).filter(name::equalsIgnoreCase).findFirst()
                    .orElseThrow(() -> new IllegalStateException("a mask on a column the table does not have: " + name));
            if (masks.put(column, expression) != null) {
                throw new IllegalStateException("two masks on the column " + column);
            }
        });
        if (Stream.concat(answer.rowFilters().stream(), masks.values().stream()).anyMatch(String::isBlank)) {
            throw new IllegalStateException("an empty expression");
        }
        if (!masks.isEmpty()) {
            engineColumns.forEach((name, type) -> {
                if (isHidden(name) && !HARMLESS_HIDDEN_COLUMNS.contains(name)) {
                    masks.put(name, "CAST(NULL AS " + type + ")");
                }
            });
        }
        return new LakeRestrictions(answer.rowFilters(), masks);
    }

    private static boolean isHidden(String column) {
        return column.startsWith("$");
    }

    /** A module that refuses says why to the reader; a module that fails only says so in the logs. */
    private static Throwable refusal(String what, LakeReader reader, TableEngine table, Throwable cause) {
        if (cause instanceof InternalException) {
            return cause;
        }
        log.warn("Read refused, {} {} for {} {} is not known: {}", what, table.qualifiedName(), reader.type(), reader.id(), cause.toString());
        return new ServiceUnavailableException("lake access");
    }
}

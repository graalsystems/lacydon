package graal.systems.system.iceberg;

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
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTable;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.system.LakeSession;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** An add-on module in memory: the tables named in {@link #restricted} hide something from everybody. */
final class FakeLakeAccess implements LakeAccessInputPort {

    boolean governed = true;
    /** Set: the module fails with it. */
    RuntimeException failure;
    final Set<String> restricted = ConcurrentHashMap.newKeySet();
    /** Set: as a module that hides what it does not know. The catalog knows {@link #remembered} and {@link #places}. */
    boolean refusesUnknown;
    /** Tables that grew a hidden column since the catalog last looked: only a read of the whole table finds it. */
    final Set<String> grown = ConcurrentHashMap.newKeySet();
    /** The names the catalog knows or remembers, whether the engine still has them or not. */
    final Set<String> remembered = ConcurrentHashMap.newKeySet();
    /** name → directories ({@code s3://…/}): where the catalog knows, or remembers, that a table keeps or kept its files. */
    final Map<String, Set<String>> places = new ConcurrentHashMap<>();
    /** How long the catalog and the module take to answer. */
    Duration delay = Duration.ZERO;
    /** The names the catalog has read again where the engine keeps them, one per question. */
    final List<String> readAgain = new CopyOnWriteArrayList<>();
    /** {@code "<reader type> <reader id> <table>"}, one per question. */
    final List<String> asked = new CopyOnWriteArrayList<>();
    final List<LakeTableAccess> recorded = new CopyOnWriteArrayList<>();

    /** The catalog knows this table, or remembers it once it is dropped, and where its files are. */
    void knows(String table, String... locations) {
        this.places.put(table, Stream.of(locations).map(l -> l.endsWith("/") ? l : l + "/").collect(Collectors.toSet()));
    }

    private boolean known(String table) {
        return !this.refusesUnknown || this.remembered.contains(table) || this.places.containsKey(table);
    }

    private <T> Mono<T> later(Mono<T> answer) {
        return this.delay.isZero() ? answer : answer.delaySubscription(this.delay);
    }

    /** What the files are asked about, with this module. */
    LakeFiles files() {
        LakeCatalogAdapter catalog = catalog();
        return new LakeFiles(() -> this, () -> catalog, "iceberg");
    }

    private LakeCatalogAdapter catalog() {
        LakeCatalogAdapter catalog = Mockito.mock(LakeCatalogAdapter.class);
        Mockito.when(catalog.refresh(Mockito.any(), Mockito.any())).thenAnswer(i -> later(Mono.defer(() -> {
            String table = i.<TableEngine>getArgument(1).name();
            this.readAgain.add(table);
            return known(table) ? Mono.just(Mockito.mock(LakeTable.class)) : Mono.empty();
        })));
        Mockito.when(catalog.sharing(Mockito.any(), Mockito.any(), Mockito.any())).thenAnswer(i -> Flux.defer(() -> {
            TableEngine table = i.getArgument(1);
            Set<String> here = new HashSet<>(this.places.getOrDefault(table.name(), Set.of()));
            Optional.ofNullable(i.<String>getArgument(2)).ifPresent(here::add);
            return Flux.fromStream(this.places.entrySet().stream().filter(p -> !p.getKey().equals(table.name()))
                    .flatMap(p -> p.getValue().stream().filter(d -> here.stream().anyMatch(h -> h.startsWith(d) || d.startsWith(h)))
                            .map(d -> new TableDirectory(new TableEngine(table.catalog(), table.namespace(), p.getKey()), d))));
        }));
        return catalog;
    }

    @Override
    public boolean isGoverned() {
        return this.governed;
    }

    @Override
    public Mono<LakeReader> readerOf(Tenant tenant, LakeSession session) {
        LakeReader.Type type = session.principal() == LakeSession.Principal.CLIENT ? LakeReader.Type.CLIENT : LakeReader.Type.USER;
        return Mono.just(new LakeReader(tenant.getId(), type, session.id(), Set.of()));
    }

    @Override
    public Mono<Boolean> mayRead(Tenant tenant, LakeSession session, TableEngine table) {
        return Mono.error(new AssertionError("the rights of the files are those of the catalog"));
    }

    @Override
    public Flux<TableEngine> readableAmong(Tenant tenant, LakeSession session, Set<TableEngine> tables) {
        return Flux.error(new AssertionError("the rights of the files are those of the catalog"));
    }

    @Override
    public Mono<LakeRestrictions> restrictionsOf(Tenant tenant, LakeReader reader, TableEngine table, Map<String, String> engineColumns) {
        return answer(reader, table, false);
    }

    @Override
    public Mono<LakeRestrictions> restrictionsNaming(Tenant tenant, LakeReader reader, TableEngine table, Set<String> columns) {
        return Mono.error(new AssertionError("files hold every column, not the named ones"));
    }

    @Override
    public Mono<LakeRestrictions> restrictionsOfWholeTable(Tenant tenant, LakeReader reader, TableEngine table) {
        return answer(reader, table, true);
    }

    @Override
    public Mono<String> tableIdOf(Tenant tenant, TableEngine table) {
        return Mono.empty();
    }

    private Mono<LakeRestrictions> answer(LakeReader reader, TableEngine table, boolean whole) {
        return Mono.defer(() -> {
            this.asked.add(reader.type() + " " + reader.id() + " " + table.qualifiedName());
            if (this.failure != null) {
                return Mono.error(this.failure);
            }
            boolean hidden = this.restricted.contains(table.name())
                    || whole && this.grown.contains(table.name())
                    || !known(table.name());
            return later(Mono.just(hidden ? new LakeRestrictions(List.of(), Map.of("salary", "NULL")) : LakeRestrictions.NONE));
        });
    }

    @Override
    public Mono<Void> reading(LakeTableAccess access) {
        return Mono.fromRunnable(() -> this.recorded.add(access));
    }

    List<String> recordedTables() {
        return this.recorded.stream().map(a -> a.table().name()).toList();
    }
}

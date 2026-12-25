package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableDirectory;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.core.extension.LakeTableAccess;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.system.LakeSession;
import graal.systems.system.TenantSchemas;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import org.apache.commons.lang3.StringUtils;
import org.apache.iceberg.exceptions.ForbiddenException;
import org.apache.iceberg.exceptions.NoSuchTableException;
import org.springframework.security.core.Authentication;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The one question before the FILES of a table of the lake are handed over (ADR 0136), asked by graal-api's catalog facade
 * and by the relay of Polaris: masks and row filters only exist in the SQL engine, so a table of which anything is hidden
 * from this reader is refused. Without an add-on module nothing is asked.
 *
 * <p>A rule follows a table, and a table owns its files: those a dropped one left are still its own, as long as the
 * platform's catalog remembers where they were.</p>
 */
public class LakeFiles {

    /** A table read file by file is one opening, not thousands: it is recorded again after this long. */
    static final Duration ONE_OPENING = Duration.ofMinutes(1);
    /** How long a file of an open table is served without asking again. Never a refusal, never an error. */
    static final Duration STILL_OPEN = Duration.ofSeconds(30);
    /** The name of a directory the SQL engine makes for a table: its name, and something unique. */
    private static final Pattern DIRECTORY_OF_THE_ENGINE = Pattern.compile(".*-[0-9a-f]{32}");

    /** No add-on module can ever answer: every table is as open as the rights make it. After the durations it reads. */
    public static final LakeFiles NONE = new LakeFiles(() -> null, () -> null, "iceberg");

    /**
     * Who opens files, and where.
     *
     * @param root  where the tables of the tenant are created, each in the directory of its name ({@code s3://bucket/…/t_x/})
     * @param runId {@code null} unless a run asks
     */
    record Caller(Tenant tenant, String root, LakeSession session, String runId) {
    }

    /**
     * What the catalog knows of the directory of one name under the root.
     *
     * @param known  the name is, or was, that of a table
     * @param tables whose files are in this directory, or in one above it or under it
     */
    private record Place(String name, String directory, boolean known, List<TableDirectory> tables) {

        /** The tables this path belongs to. When none says so, what lies under a known name was left by its table. */
        Set<String> owners(String path) {
            Set<String> owners = named(path::startsWith);
            return owners.isEmpty() && this.known && path.startsWith(this.directory) ? Set.of(this.name) : owners;
        }

        Set<String> named(Predicate<String> directory) {
            return this.tables.stream().filter(t -> directory.test(t.directory())).map(t -> t.table().name())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }
    }

    private final Supplier<LakeAccessInputPort> access;
    private final Supplier<LakeCatalogAdapter> catalog;
    private final String engineCatalog;
    /** Reader, run and table → the record of this opening. */
    private final Cache<String, Mono<Void>> recorded = CacheBuilder.newBuilder()
            .expireAfterWrite(ONE_OPENING).maximumSize(10_000).build();
    /** Reader, run and table → who reads, a table that is open to them. */
    private final Cache<String, Mono<LakeReader>> opened = CacheBuilder.newBuilder()
            .expireAfterWrite(STILL_OPEN).maximumSize(10_000).build();
    /** Reader, run and name → this name is of no table yet, and they may create it. */
    private final Cache<String, Boolean> unborn = CacheBuilder.newBuilder()
            .expireAfterWrite(STILL_OPEN).maximumSize(10_000).build();
    /** Tenant and name → what the catalog knows of it. */
    private final Cache<String, Mono<Place>> places = CacheBuilder.newBuilder()
            .expireAfterWrite(STILL_OPEN).maximumSize(10_000).build();

    /** Suppliers: a module is looked up at each call, never kept. */
    public LakeFiles(Supplier<LakeAccessInputPort> access, Supplier<LakeCatalogAdapter> catalog, String engineCatalog) {
        this.access = access;
        this.catalog = catalog;
        this.engineCatalog = engineCatalog;
    }

    /** False without a module: the caller then does exactly what it did before. */
    public boolean governed() {
        LakeAccessInputPort port = this.access.get();
        return port != null && port.isGoverned();
    }

    /**
     * The session a caller stands for, as the rules know them: the identifier their assignments carry. A run token is its
     * job's identity. Empty when nothing names the caller, or names them in a way the engine could not repeat.
     */
    public static Optional<LakeSession> sessionOf(Authentication authentication) {
        if (!(authentication instanceof InternalAuthentication caller)) {
            return Optional.empty();
        }
        LakeSession.Principal principal = AuthenticationType.USER != caller.getType() ? LakeSession.Principal.CLIENT
                : caller.isAdmin() ? LakeSession.Principal.ADMIN : LakeSession.Principal.USER;
        try {
            return Optional.ofNullable(AbstractRbacService.principalIdOf(caller))
                    .map(id -> new LakeSession(LakeSession.Use.READ, principal, id));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Completes when this reader sees the whole table; refused (403) when anything of it is hidden. Records nothing. */
    Mono<Void> check(Caller caller, String table) {
        return allowed(caller, table).then();
    }

    /** {@link #check}, then tells the listeners that the files of the table are about to be opened. */
    Mono<Void> open(Caller caller, String table) {
        return allowed(caller, table).flatMap(reader -> opening(caller, reader, table));
    }

    private Mono<Void> opening(Caller caller, LakeReader reader, String table) {
        return record(caller, reader, table)
                // The files read next are of this opening.
                .then(Mono.fromRunnable(() -> this.recorded.put(key(caller, table), Mono.empty())));
    }

    /**
     * Before a load: a name nobody has ever known is answered "no such table", which hands over nothing. A client that is
     * about to create a table asks this first, and takes any other refusal for a failure.
     */
    Mono<Void> exists(Caller caller, String table) {
        return Mono.defer(() -> {
            LakeCatalogAdapter knows = this.catalog.get();
            if (knows == null || !plain(table)) {
                return Mono.empty();
            }
            return knows.refresh(caller.tenant(), engine(caller, table)).hasElement()
                    .flatMap(known -> known ? Mono.<Void>empty()
                            : Mono.error(new NoSuchTableException("Table does not exist: %s", table)));
        });
    }

    /**
     * A name under which files are about to be written: a table being created, or the destination of a rename. A name
     * nobody has ever known holds nothing to hide, and a module that hides what it does not know would refuse it for ever.
     * A name the catalog knows, or remembers, is asked as any other: the files of a dropped table could come back.
     *
     * @param record the answer hands over the means to reach the table's directory
     */
    Mono<Void> create(Caller caller, String table, boolean record) {
        return Mono.defer(() -> {
            if (DIRECTORY_OF_THE_ENGINE.matcher(table).matches()) {
                // The catalog remembers one directory per name, the last: under such a name a table would take over a former one.
                return Mono.error(notAccepted(table));
            }
            LakeCatalogAdapter knows = this.catalog.get();
            Mono<Boolean> known = knows == null || !plain(table) ? Mono.just(true)
                    : knows.refresh(caller.tenant(), engine(caller, table)).hasElement();
            // The table was read again just above: what the catalog knows of the name is what is asked about.
            return known.flatMap(k -> {
                if (!k) {
                    return others(caller, table);
                }
                Mono<LakeReader> reader = allowed(caller, table, (port, who) ->
                        port.restrictionsOf(caller.tenant(), who, engine(caller, table), Map.of()))
                        .delayUntil(who -> others(caller, table));
                return record ? reader.flatMap(who -> opening(caller, who, table)) : reader.then();
            });
        });
    }

    /**
     * Before one file is read: every table it belongs to must be open. An open answer is believed for {@link #STILL_OPEN},
     * and recorded once per reader, run and table within {@link #ONE_OPENING}. A table being created has files before it
     * exists: a file of no table is for who may write the lake, who could create that table there.
     *
     * @param mayWrite may the caller write the lake? Asked only for a file of no table
     */
    Mono<Void> openFile(Caller caller, String file, Mono<Boolean> mayWrite) {
        return Mono.defer(() -> {
            String name = nameAt(caller, file);
            if (!plain(name)) {
                return Mono.error(ofNoTable(file));
            }
            String key = key(caller, name);
            Mono<Place> before = this.places.getIfPresent(placeKey(caller, name));
            return (before == null ? place(caller, name) : before.flatMap(place ->
                            !place.owners(file).isEmpty() || this.unborn.getIfPresent(key) != null ? Mono.just(place)
                                    // Only a catalog read since the question may say "no table": a commit may just have made it.
                                    : placeNow(caller, name)))
                    .flatMap(place -> {
                        Set<String> owners = place.owners(file);
                        if (!owners.isEmpty()) {
                            return openFiles(caller, owners);
                        }
                        if (DIRECTORY_OF_THE_ENGINE.matcher(name).matches() || !file.startsWith(place.directory())) {
                            return Mono.error(ofNoTable(file));
                        }
                        return this.unborn.getIfPresent(key) != null ? Mono.empty()
                                : mayWrite.filter(yes -> yes).switchIfEmpty(Mono.error(() -> ofNoTable(file)))
                                        .doOnNext(yes -> this.unborn.put(key, true)).then();
                    });
        });
    }

    /**
     * Before the names of the files that begin with {@code prefix} are read, which tell the values of the partitions: it is
     * inside the directory of a table, and every table it shows is open. Asked each time.
     */
    Mono<Void> list(Caller caller, String prefix) {
        return Mono.defer(() -> {
            ForbiddenException refusal = new ForbiddenException("Refusing to list %s: it is not the directory of a table", prefix);
            String name = nameAt(caller, prefix);
            if (!plain(name) || !prefix.startsWith(caller.root() + name + "/")) {
                return Mono.error(refusal);
            }
            return placeNow(caller, name).flatMap(place -> {
                if (place.owners(prefix).isEmpty()) {
                    return Mono.error(refusal);
                }
                Set<String> shown = new LinkedHashSet<>(place.owners(prefix));
                shown.addAll(place.named(directory -> directory.startsWith(prefix)));
                return Flux.fromIterable(shown).concatMap(table -> whole(caller, table)).then();
            });
        });
    }

    private Mono<Place> placeNow(Caller caller, String name) {
        this.places.invalidate(placeKey(caller, name));
        return place(caller, name);
    }

    private Mono<Place> place(Caller caller, String name) {
        String directory = caller.root() + name + "/";
        return once(this.places, placeKey(caller, name), () -> {
            LakeCatalogAdapter knows = this.catalog.get();
            if (knows == null) {
                return Mono.just(new Place(name, directory, true, List.of()));
            }
            // The table of that name first, read again where the engine keeps it: only then does the catalog know a new one.
            return knows.refresh(caller.tenant(), engine(caller, name)).hasElement()
                    .flatMap(known -> knows.sharing(caller.tenant(), engine(caller, ""), directory).collectList()
                            .map(tables -> new Place(name, directory, known, tables)));
        });
    }

    /** All of these tables must be open. */
    private Mono<Void> openFiles(Caller caller, Collection<String> tables) {
        return Flux.fromIterable(tables)
                // Every table first: the refusal of one leaves no record of another.
                .concatMap(t -> once(this.opened, key(caller, t), () -> whole(caller, t)).map(reader -> Map.entry(t, reader)))
                .collectList()
                .flatMapMany(Flux::fromIterable)
                .concatMap(t -> once(this.recorded, key(caller, t.getKey()), () -> record(caller, t.getValue(), t.getKey())))
                .then();
    }

    /** One question for all who ask it while its answer is believed. A refusal, or an error, is only told to those who wait. */
    private static <T> Mono<T> once(Cache<String, Mono<T>> answers, String key, Supplier<Mono<T>> question) {
        return Mono.defer(() -> answers.asMap().computeIfAbsent(key, k ->
                Mono.defer(question).doOnError(e -> answers.invalidate(k)).cache()));
    }

    private static String key(Caller caller, String table) {
        return caller.tenant().getId() + "\n" + caller.session().principal() + "\n" + caller.session().user() + "\n"
                + caller.runId() + "\n" + table;
    }

    private static String placeKey(Caller caller, String name) {
        return caller.tenant().getId() + "\n" + name;
    }

    /** What follows the root in this path, up to the next slash: a table is created there under this name. */
    private static String nameAt(Caller caller, String path) {
        return path.startsWith(caller.root()) ? StringUtils.substringBefore(path.substring(caller.root().length()), "/") : "";
    }

    /** A name with a path in it would be another directory than the one the rules were asked about. */
    private static boolean plain(String table) {
        return !table.isEmpty() && !table.contains("/") && !table.contains("\\") && !".".equals(table) && !"..".equals(table);
    }

    /** The whole table is open, and with it every other that keeps, or kept, its files in the same place. */
    private Mono<LakeReader> allowed(Caller caller, String table) {
        return whole(caller, table).delayUntil(reader -> others(caller, table));
    }

    /** The whole table is judged, every column it has now: its files hold one added since the catalog last looked. */
    private Mono<LakeReader> whole(Caller caller, String table) {
        return allowed(caller, table, (port, who) -> port.restrictionsOfWholeTable(caller.tenant(), who, engine(caller, table)));
    }

    /** Whoever opens the directory of a table opens what others have there: a table inside it, or what a dropped one left. */
    private Mono<Void> others(Caller caller, String table) {
        return Flux.defer(() -> {
                    LakeCatalogAdapter knows = this.catalog.get();
                    return knows == null ? Flux.<TableDirectory>empty()
                            // The directory of its name too: a table made again since the catalog last looked is there.
                            : knows.sharing(caller.tenant(), engine(caller, table), caller.root() + table + "/");
                })
                .map(directory -> directory.table().name())
                .distinct()
                .concatMap(other -> whole(caller, other).onErrorMap(ForbiddenException.class, e -> new ForbiddenException(
                        "%s keeps, or kept until it was dropped, files in the directory of %s. %s", other, table, e.getMessage())))
                .then();
    }

    private Mono<LakeReader> allowed(Caller caller, String table,
                                     BiFunction<LakeAccessInputPort, LakeReader, Mono<LakeRestrictions>> question) {
        return Mono.defer(() -> {
            if (!plain(table)) {
                return Mono.error(notAccepted(table));
            }
            LakeAccessInputPort port = this.access.get();
            return port.readerOf(caller.tenant(), caller.session())
                    .flatMap(reader -> question.apply(port, reader)
                            .switchIfEmpty(Mono.error(() -> new IllegalStateException("no answer on " + engine(caller, table).qualifiedName())))
                            .flatMap(restrictions -> restrictions.isEmpty() ? Mono.just(reader) : Mono.error(hidden(table))))
                    // Silence is never an authorisation.
                    .switchIfEmpty(Mono.error(() -> new IllegalStateException("no reader")));
        });
    }

    private Mono<Void> record(Caller caller, LakeReader reader, String table) {
        TableEngine engine = engine(caller, table);
        LakeAccessInputPort port = this.access.get();
        return port.tableIdOf(caller.tenant(), engine).map(Optional::of).defaultIfEmpty(Optional.empty())
                .flatMap(tableId -> port.reading(new LakeTableAccess(reader, tableId.orElse(null), engine, Set.of(),
                        LakeTableAccess.Via.FILES, LakeRestrictions.NONE, null, null, caller.runId())));
    }

    private TableEngine engine(Caller caller, String table) {
        return new TableEngine(this.engineCatalog, TenantSchemas.of(caller.tenant()), table);
    }

    private static ForbiddenException notAccepted(String table) {
        return new ForbiddenException("Table name not accepted while the reads of the lake are governed: %s", table);
    }

    private static ForbiddenException ofNoTable(String file) {
        return new ForbiddenException("Refusing to read %s: it is the file of no table", file);
    }

    private static ForbiddenException hidden(String table) {
        return new ForbiddenException("Table %s has columns or rows hidden from this identity: its files cannot be opened. "
                + "Query it through SQL, or have the identity cleared to read the whole table.", table);
    }
}

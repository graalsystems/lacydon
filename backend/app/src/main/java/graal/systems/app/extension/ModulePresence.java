package graal.systems.app.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.PlatformModule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * A module that guards data cannot disappear without a word (ADR 0130).
 *
 * <p>The database remembers the modules it has run with ({@code s_system.platform_module}). When one that
 * {@linkplain PlatformModule#guardsData() guards data} is no longer on the classpath — the image without the
 * module deployed by mistake, a jar lost by a build — the restrictions it applied are gone, and nothing else
 * would show it: every query would simply return more. The platform refuses to start instead, and
 * the message says what to do. With several replicas the others keep serving; with one, the platform is down
 * until the operator has answered.</p>
 *
 * <p>The operator who really removes a module names it once in {@code graal.modules.removed}
 * ({@code GRAAL_MODULES_REMOVED}). An installed module that is still named there stops the startup too: a
 * leftover of that setting would switch this check off for good.</p>
 *
 * <h2>When</h2>
 * <p>First of the {@code Lifecycle}s: after the migrations, before the schedulers and before the web server
 * listens. Not at bean creation, where the training of the AOT cache has no database.</p>
 */
@Slf4j
@Component
public class ModulePresence implements SmartLifecycle {

    /** Before every other lifecycle: the web server and the schedulers have the highest phases. */
    static final int PHASE = Integer.MIN_VALUE + 1000;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final ModuleRegistry registry;
    private final DatabaseClient db;
    private final Set<String> removed;
    private volatile boolean running;

    @Autowired
    public ModulePresence(ModuleRegistry registry, DatabaseClient db, @Value("${graal.modules.removed:}") List<String> removed) {
        this.registry = registry;
        this.db = db;
        this.removed = removed.stream().map(String::trim).filter(id -> !id.isEmpty()).collect(Collectors.toCollection(TreeSet::new));
    }

    @Override
    public void start() {
        verify().block(TIMEOUT);
        this.running = true;
    }

    Mono<Void> verify() {
        Map<String, PlatformModule> installed = this.registry.modules().stream()
                .collect(Collectors.toMap(PlatformModule::id, Function.identity(), (a, b) -> a, TreeMap::new));
        Set<String> contradictory = new TreeSet<>(this.removed);
        contradictory.retainAll(installed.keySet());
        if (!contradictory.isEmpty()) {
            return Mono.error(new IllegalStateException("Add-on modules: " + contradictory + " installed AND listed in "
                    + "graal.modules.removed. Take them out of that list (GRAAL_MODULES_REMOVED): it is only for the "
                    + "startup that follows a removal"));
        }
        return guarding()
                .filter(id -> !installed.containsKey(id))
                .collect(Collectors.toCollection(TreeSet::new))
                .flatMap(absent -> {
                    Set<String> unexplained = new TreeSet<>(absent);
                    unexplained.removeAll(this.removed);
                    if (!unexplained.isEmpty()) {
                        return Mono.error(new IllegalStateException("Add-on modules: this platform ran with " + unexplained
                                + ", which restricts access to data, and it is not in this image. Starting would lift those "
                                + "restrictions silently. Deploy the image that carries it — or, if it was removed on "
                                + "purpose, set graal.modules.removed (GRAAL_MODULES_REMOVED) to " + String.join(",", unexplained)));
                    }
                    absent.forEach(id -> log.warn("Add-on module {} removed by the operator: what it restricted no longer is", id));
                    return Flux.fromIterable(this.removed).concatMap(this::forget)
                            .thenMany(Flux.fromIterable(installed.values()).concatMap(this::remember))
                            .then();
                });
    }

    private Flux<String> guarding() {
        return this.db.sql("select id from s_system.platform_module where guards_data")
                .map((row, metadata) -> row.get("id", String.class)).all();
    }

    private Mono<Long> forget(String id) {
        return this.db.sql("delete from s_system.platform_module where id = :id").bind("id", id).fetch().rowsUpdated();
    }

    private Mono<Long> remember(PlatformModule module) {
        return this.db.sql("insert into s_system.platform_module (id, version, guards_data, first_seen, last_seen) "
                        + "values (:id, :version, :guards, now(), now()) on conflict (id) do update "
                        + "set version = excluded.version, guards_data = excluded.guards_data, last_seen = excluded.last_seen")
                .bind("id", module.id()).bind("version", String.valueOf(module.version())).bind("guards", module.guardsData())
                .fetch().rowsUpdated();
    }

    @Override
    public void stop() {
        this.running = false;
    }

    @Override
    public boolean isRunning() {
        return this.running;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}

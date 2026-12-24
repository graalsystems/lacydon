package graal.systems.app.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations;
import graal.systems.core.extension.ModuleMigration;
import graal.systems.core.extension.PlatformModule;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The add-on modules found on the classpath (ADR 0130), checked once: a module the platform cannot
 * honor stops the startup, with the reason. None is the normal case.
 */
@Slf4j
@Component
public class ModuleRegistry {

    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9-]{1,62}");
    private static final Pattern SCHEMA = Pattern.compile("s_[a-z][a-z0-9_]{0,60}");
    private static final Pattern CHANGELOG = Pattern.compile("classpath:/db/changelog/[A-Za-z0-9][A-Za-z0-9._/-]*\\.(xml|yaml|sql)");

    private final List<PlatformModule> modules;
    private final List<GraalMigrations.Migration> migrations;

    @Autowired
    public ModuleRegistry(ObjectProvider<PlatformModule> modules) {
        this(modules.orderedStream().toList());
    }

    ModuleRegistry(List<PlatformModule> modules) {
        Map<String, PlatformModule> byId = new TreeMap<>();
        Map<String, String> owners = new HashMap<>();
        List<GraalMigrations.Migration> contributed = new ArrayList<>();
        for (PlatformModule module : modules) {
            String id = module.id();
            check(id != null && ID.matcher(id).matches(), "\"" + id + "\" is not a valid module id (" + ID + ")");
            check(module.extensionApi() == PlatformModule.EXTENSION_API,
                    "module " + id + " " + module.version() + " was built for version " + module.extensionApi()
                            + " of the extension points, this platform offers version " + PlatformModule.EXTENSION_API
                            + ": install the build of the module made for this version of the platform");
            check(byId.put(id, module) == null, "module " + id + " is present twice on the classpath");
        }
        // Sorted by identifier: the order of the jars on the classpath must not change the fingerprint of the migrations.
        byId.forEach((id, module) -> module.migrations().forEach(migration -> contributed.add(checked(id, migration, owners))));
        this.modules = List.copyOf(byId.values());
        this.migrations = List.copyOf(contributed);
        this.modules.forEach(m -> log.info("Add-on module {} {} ({})", m.id(), m.version(), String.join(", ", m.features())));
    }

    /** The modules, sorted by identifier. */
    public List<PlatformModule> modules() {
        return this.modules;
    }

    /** The changelogs of the modules, to be played after those of the platform. */
    public List<GraalMigrations.Migration> migrations() {
        return this.migrations;
    }

    private static GraalMigrations.Migration checked(String id, ModuleMigration migration, Map<String, String> owners) {
        String schema = migration.schema();
        check(schema != null && SCHEMA.matcher(schema).matches(),
                "module " + id + ": \"" + schema + "\" is not a valid schema name (" + SCHEMA + ")");
        check(!GraalMigrations.schemas().contains(schema),
                "module " + id + " targets " + schema + ", a schema of the platform: a module only writes in its own");
        String owner = owners.putIfAbsent(schema, id);
        check(owner == null || owner.equals(id), "modules " + owner + " and " + id + " both target the schema " + schema);
        String changeLog = migration.changeLog();
        // Outside db/changelog/, a changed changelog would not change the fingerprint: Liquibase would be
        // skipped and the module would run on yesterday's tables.
        check(changeLog != null && CHANGELOG.matcher(changeLog).matches() && !changeLog.contains(".."),
                "module " + id + ": the changelog \"" + changeLog + "\" must be under classpath:/db/changelog/");
        check(GraalMigrations.MIGRATIONS.stream().noneMatch(m -> m.changeLog().equals(changeLog)),
                "module " + id + ": " + changeLog + " is a changelog of the platform");
        return new GraalMigrations.Migration(schema, changeLog);
    }

    private static void check(boolean condition, String problem) {
        if (!condition) {
            throw new IllegalStateException("Add-on modules: " + problem);
        }
    }
}

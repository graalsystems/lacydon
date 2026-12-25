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
import graal.systems.core.extension.PlatformModule;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.r2dbc.core.DatabaseClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/** The memory of the installed modules (ADR 0130): what stops the startup, and what lets it go. */
class ModulePresenceTest {

    private static DatabaseClient db;

    @BeforeAll
    static void database() throws Exception {
        ReplicaTestDatabase database = ReplicaTestDatabase.create("module_presence");
        GraalMigrations migrations = new GraalMigrations(database.dataSource(), "graal", Map.of());
        migrations.setResourceLoader(new DefaultResourceLoader());
        migrations.afterPropertiesSet();
        db = database.newDatabaseClient();
    }

    @BeforeEach
    void empty() {
        db.sql("delete from s_system.platform_module").fetch().rowsUpdated().block();
    }

    private static PlatformModule module(String id, boolean guardsData) {
        return new PlatformModule() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String name() {
                return id;
            }

            @Override
            public String version() {
                return "1";
            }

            @Override
            public int extensionApi() {
                return PlatformModule.EXTENSION_API;
            }

            @Override
            public boolean guardsData() {
                return guardsData;
            }
        };
    }

    private static void start(List<PlatformModule> modules, String... removed) {
        new ModulePresence(new ModuleRegistry(modules), db, List.of(removed)).verify().block(Duration.ofSeconds(30));
    }

    private static List<String> remembered() {
        return db.sql("select id from s_system.platform_module order by id")
                .map((row, metadata) -> row.get("id", String.class)).all().collectList().block();
    }

    @Test
    @DisplayName("a platform that never had a module starts, and remembers nothing")
    void neverAnyModule() {
        start(List.of());
        assertThat(remembered()).isEmpty();
    }

    @Test
    @DisplayName("a module that does not guard data comes and goes freely")
    void aHarmlessModuleComesAndGoes() {
        start(List.of(module("reports", false)));
        assertThat(remembered()).containsExactly("reports");
        start(List.of());
    }

    @Test
    @DisplayName("a module that guards data cannot vanish: refused until the operator names it, once")
    void aGuardingModuleCannotVanish() {
        start(List.of(module("masks", true), module("reports", false)));
        assertThatIllegalStateException().isThrownBy(() -> start(List.of(module("reports", false))))
                .withMessageContaining("[masks]").withMessageContaining("GRAAL_MODULES_REMOVED) to masks");
        // Naming another one changes nothing.
        assertThatIllegalStateException().isThrownBy(() -> start(List.of(), "reports")).withMessageContaining("[masks]");

        start(List.of(module("reports", false)), "masks");
        assertThat(remembered()).containsExactly("reports");
        // The removal is recorded: the next startup no longer needs the setting.
        start(List.of(module("reports", false)));
    }

    @Test
    @DisplayName("an installed module still named in graal.modules.removed stops the startup: that leftover would switch the check off")
    void aLeftoverSettingIsRefused() {
        assertThatIllegalStateException().isThrownBy(() -> start(List.of(module("masks", true)), " masks ", ""))
                .withMessageContaining("[masks] installed AND listed");
        assertThat(remembered()).isEmpty();
    }
}

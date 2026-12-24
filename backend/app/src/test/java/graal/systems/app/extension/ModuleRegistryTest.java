package graal.systems.app.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.liquibase.GraalMigrations.Migration;
import graal.systems.core.extension.ModuleMigration;
import graal.systems.core.extension.PlatformModule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

/** What the platform accepts and refuses from an add-on module (ADR 0130). */
class ModuleRegistryTest {

    record Module(String id, int extensionApi, List<ModuleMigration> migrations) implements PlatformModule {

        Module(String id, ModuleMigration... migrations) {
            this(id, EXTENSION_API, List.of(migrations));
        }

        @Override
        public String name() {
            return "Module " + this.id;
        }

        @Override
        public String version() {
            return "1.2.3";
        }

        @Override
        public List<String> features() {
            return List.of("feature-of-" + this.id);
        }
    }

    private static final String CHANGELOG = "classpath:/db/changelog/sample/master.xml";

    private static void refused(String reason, PlatformModule... modules) {
        assertThatIllegalStateException().isThrownBy(() -> new ModuleRegistry(List.of(modules))).withMessageContaining(reason);
    }

    @Test
    @DisplayName("no module is the normal case: empty list, no migration")
    void noModule() {
        ModuleRegistry registry = new ModuleRegistry(List.of());
        assertThat(registry.modules()).isEmpty();
        assertThat(registry.migrations()).isEmpty();
        assertThat(ModuleRoutes.body(registry.modules())).isEqualTo(Map.of("extension_api", 1, "modules", List.of()));
    }

    @Test
    @DisplayName("modules and migrations are sorted by identifier, whatever the order of the classpath")
    void sortedByIdentifier() {
        Module b = new Module("beta", new ModuleMigration("s_beta", "classpath:/db/changelog/beta/one.xml"),
                new ModuleMigration("s_beta", "classpath:/db/changelog/beta/two.xml"));
        Module a = new Module("alpha", new ModuleMigration("s_alpha", "classpath:/db/changelog/alpha/one.xml"));
        for (List<PlatformModule> order : List.of(List.<PlatformModule>of(b, a), List.<PlatformModule>of(a, b))) {
            ModuleRegistry registry = new ModuleRegistry(order);
            assertThat(registry.modules()).containsExactly(a, b);
            assertThat(registry.migrations()).containsExactly(
                    new Migration("s_alpha", "classpath:/db/changelog/alpha/one.xml"),
                    new Migration("s_beta", "classpath:/db/changelog/beta/one.xml"),
                    new Migration("s_beta", "classpath:/db/changelog/beta/two.xml"));
        }
        assertThat(ModuleRoutes.body(List.of(a)).get("modules")).isEqualTo(List.of(
                Map.of("id", "alpha", "name", "Module alpha", "version", "1.2.3", "features", List.of("feature-of-alpha"))));
    }

    @Test
    @DisplayName("refused: a module built for another version of the extension points")
    void anotherVersionOfTheExtensionPoints() {
        refused("module sample 1.2.3 was built for version 2 of the extension points, this platform offers version 1",
                new Module("sample", 2, List.of()));
    }

    @Test
    @DisplayName("refused: an invalid identifier, or the same one twice")
    void identifiers() {
        refused("is not a valid module id", new Module("Sample"));
        refused("is not a valid module id", new Module("a/../b"));
        refused("module sample is present twice", new Module("sample"), new Module("sample"));
    }

    @Test
    @DisplayName("refused: a migration in a schema of the platform, in that of another module, or outside db/changelog")
    void migrations() {
        refused("a schema of the platform", new Module("sample", new ModuleMigration("s_iam", CHANGELOG)));
        refused("is not a valid schema name", new Module("sample", new ModuleMigration("public", CHANGELOG)));
        refused("is not a valid schema name", new Module("sample", new ModuleMigration("s_a; drop schema s_iam", CHANGELOG)));
        refused("both target the schema s_shared", new Module("one", new ModuleMigration("s_shared", CHANGELOG)),
                new Module("two", new ModuleMigration("s_shared", "classpath:/db/changelog/two.xml")));
        refused("must be under classpath:/db/changelog/", new Module("sample", new ModuleMigration("s_sample", "classpath:/sample/master.xml")));
        refused("must be under classpath:/db/changelog/",
                new Module("sample", new ModuleMigration("s_sample", "classpath:/db/changelog/../../sample.xml")));
        refused("is a changelog of the platform",
                new Module("sample", new ModuleMigration("s_sample", "classpath:/db/changelog/db.changelog-iam-master.xml")));
    }
}

package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0118: the rules of a {@code dbmate} job and of a {@code dbt} project pulled from git, refused with a 400
 * that names the field.
 */
class DbmateProgramsTest {

    private static ConnectionBinding destination() {
        ConnectionBinding binding = new ConnectionBinding();
        binding.setRole(ConnectionBinding.DESTINATION);
        binding.setPrefix("DB");
        binding.setConnectionId("00000000-0000-4000-8000-000000000001");
        return binding;
    }

    private static DbmateOptions options(Consumer<DbmateOptions> setup) {
        DbmateOptions o = new DbmateOptions();
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example.com/data/client360.git");
        repository.setRevision("main");
        o.setRepository(repository);
        o.setMigrationsDir("database/migrations");
        o.setConnectionBindings(List.of(destination()));
        setup.accept(o);
        return o;
    }

    private static void refused(DbmateOptions o, String field) {
        assertThatThrownBy(() -> DbmatePrograms.check(o)).isInstanceOf(InternalException.class)
                .hasMessageContaining("INVALID_DEFINITION").hasMessageContaining(field);
    }

    @Test
    @DisplayName("valid: up with a script after; status; DATABASE_URL in env; private repository; defaults")
    void validJobs() {
        assertThatCode(() -> DbmatePrograms.check(options(o -> {
            o.setAfter("database/scripts/apply_role_passwords.py");
            o.setPythonPath("database/scripts");
        }))).doesNotThrowAnyException();
        assertThatCode(() -> DbmatePrograms.check(options(o -> o.setCommand("status")))).doesNotThrowAnyException();
        assertThatCode(() -> DbmatePrograms.check(options(o -> {
            o.setConnectionBindings(null);
            o.setEnv(Map.of("DATABASE_URL", "postgresql://u@h/db"));
        }))).doesNotThrowAnyException();
        assertThatCode(() -> DbmatePrograms.check(options(o -> {
            o.getRepository().setUsername("graal-ci");
            o.getRepository().setPassword("a password with spaces");
            o.setMigrationsDir(null);
        }))).doesNotThrowAnyException();
        DbmateOptions defaults = options(o -> o.setMigrationsDir(null));
        assertThat(DbmatePrograms.command(defaults)).isEqualTo("up");
        assertThat(DbmatePrograms.migrationsDir(defaults)).isEqualTo("db/migrations");
    }

    @Test
    @DisplayName("the repository: mandatory, https without credentials in the URL, path without an object")
    void theRepository() {
        refused(options(o -> o.setRepository(null)), "options.repository");
        refused(options(o -> o.getRepository().setUrl("git@github.com:org/repo.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setUrl("https://user:secret@git.example.com/r.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setRevision("--upload-pack=x")), "options.repository.revision");
        refused(options(o -> o.getRepository().setPath("db")), "options.repository.path");
    }

    @ParameterizedTest(name = "migrations_dir {0}: refused")
    @ValueSource(strings = {"/etc", "../other", "a/../../b", "-x", "a b", "a:b", "src\\x", "a\nb", "a$(x)"})
    void hostileMigrationsDir(String path) {
        refused(options(o -> o.setMigrationsDir(path)), "options.migrations_dir");
    }

    @Test
    @DisplayName("command: up, migrate, status, rollback only (never drop or create)")
    void theCommand() {
        for (String command : List.of("drop", "create", "up; id", "wait", "dump", "load")) {
            refused(options(o -> o.setCommand(command)), "options.command");
        }
        for (String command : List.of("up", "migrate", "status", "rollback")) {
            assertThatCode(() -> DbmatePrograms.check(options(o -> o.setCommand(command)))).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("after: a relative .py; refused with status or rollback; relative python_path")
    void theAfterScript() {
        refused(options(o -> o.setAfter("scripts/run.sh")), "options.after");
        refused(options(o -> o.setAfter("../run.py")), "options.after");
        refused(options(o -> o.setAfter("/tmp/run.py")), "options.after");
        refused(options(o -> {
            o.setAfter("scripts/run.py");
            o.setCommand("status");
        }), "options.after");
        refused(options(o -> {
            o.setAfter("scripts/run.py");
            o.setCommand("rollback");
        }), "options.after");
        refused(options(o -> o.setPythonPath("../x")), "options.python_path");
    }

    @Test
    @DisplayName("a DATABASE_URL secret targets the database; a password in env.DATABASE_URL is refused")
    void secretTargetAndEnvPassword() {
        DbmateOptions noTarget = options(o -> o.setConnectionBindings(null));
        DbmatePrograms.check(noTarget, true);
        refused(options(o -> {
            o.setConnectionBindings(null);
            o.setEnv(Map.of("DATABASE_URL", "postgresql://u:secret@h/db"));
        }), "options.env.DATABASE_URL");
        DbmatePrograms.check(options(o -> o.setEnv(Map.of("DATABASE_URL", "postgresql://u@h:5432/db?x=a:b"))));
    }

    @Test
    @DisplayName("the targeted database: a destination binding or DATABASE_URL in env, otherwise 400")
    void theTarget() {
        refused(options(o -> o.setConnectionBindings(null)), "options.connection_bindings");
        refused(options(o -> o.setConnectionBindings(List.of())), "options.connection_bindings");
    }

    private static DbtOptions dbt(Consumer<DbtOptions> setup) {
        DbtOptions o = new DbtOptions();
        o.setAdapter("postgres");
        o.setCommand("build");
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example.com/data/client360.git");
        o.setRepository(repository);
        o.setProjectDir("transform");
        o.setProfile("transform/profiles");
        setup.accept(o);
        return o;
    }

    @Test
    @DisplayName("dbt pulled from git: valid; without a repository, no rule (previous behavior)")
    void dbtFromGit() {
        assertThatCode(() -> DbtGit.check(dbt(o -> {
        }))).doesNotThrowAnyException();
        assertThatCode(() -> DbtGit.check(dbt(o -> {
            o.setRepository(null);
            o.setProjectDir("/workspace/image/app/transform");
        }))).doesNotThrowAnyException();
        assertThatCode(() -> DbtGit.check(dbt(o -> {
            o.setProjectDir(null);
            o.setProfile(null);
        }))).doesNotThrowAnyException();
    }

    @ParameterizedTest(name = "dbt project_dir {0}: refused in git mode")
    @ValueSource(strings = {"/etc", "../other", "a/../../b", "-x", "a b", "a$(x)"})
    void dbtHostileProjectDir(String path) {
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.setProjectDir(path)))).isInstanceOf(InternalException.class)
                .hasMessageContaining("options.project_dir");
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.setProfile(path)))).isInstanceOf(InternalException.class)
                .hasMessageContaining("options.profile");
    }

    @Test
    @DisplayName("dbt pulled from git: invalid repository and path without an object refused")
    void dbtRepository() {
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.getRepository().setUrl("http://git.example.com/r.git"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.url");
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.getRepository().setPath("transform"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.path");
    }
}

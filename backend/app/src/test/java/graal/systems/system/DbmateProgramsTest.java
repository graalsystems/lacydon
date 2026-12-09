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

/** ADR 0118 : les règles d'un job {@code dbmate} et d'un projet {@code dbt} tiré de git, refusées en 400 qui nomme le champ. */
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
    @DisplayName("valides : up avec script après ; status ; DATABASE_URL dans env ; dépôt privé ; défauts")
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
            o.getRepository().setPassword("un mot de passe à espaces");
            o.setMigrationsDir(null);
        }))).doesNotThrowAnyException();
        DbmateOptions defaults = options(o -> o.setMigrationsDir(null));
        assertThat(DbmatePrograms.command(defaults)).isEqualTo("up");
        assertThat(DbmatePrograms.migrationsDir(defaults)).isEqualTo("db/migrations");
    }

    @Test
    @DisplayName("le dépôt : obligatoire, https sans identifiant dans l'URL, path sans objet")
    void theRepository() {
        refused(options(o -> o.setRepository(null)), "options.repository");
        refused(options(o -> o.getRepository().setUrl("git@github.com:org/repo.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setUrl("https://user:secret@git.example.com/r.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setRevision("--upload-pack=x")), "options.repository.revision");
        refused(options(o -> o.getRepository().setPath("db")), "options.repository.path");
    }

    @ParameterizedTest(name = "migrations_dir {0} : refusé")
    @ValueSource(strings = {"/etc", "../autre", "a/../../b", "-x", "a b", "a:b", "src\\x", "a\nb", "a$(x)"})
    void hostileMigrationsDir(String path) {
        refused(options(o -> o.setMigrationsDir(path)), "options.migrations_dir");
    }

    @Test
    @DisplayName("command : up, migrate, status, rollback seulement (jamais drop ni create)")
    void theCommand() {
        for (String command : List.of("drop", "create", "up; id", "wait", "dump", "load")) {
            refused(options(o -> o.setCommand(command)), "options.command");
        }
        for (String command : List.of("up", "migrate", "status", "rollback")) {
            assertThatCode(() -> DbmatePrograms.check(options(o -> o.setCommand(command)))).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("after : un .py relatif ; refusé avec status ou rollback ; python_path relatif")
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
    @DisplayName("un secret DATABASE_URL vise la base ; un mot de passe dans env.DATABASE_URL est refusé")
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
    @DisplayName("la base visée : une liaison destination ou DATABASE_URL dans env, sinon 400")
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
    @DisplayName("dbt tiré de git : valide ; sans repository, aucune règle (comportement d'avant)")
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

    @ParameterizedTest(name = "dbt project_dir {0} : refusé en mode git")
    @ValueSource(strings = {"/etc", "../autre", "a/../../b", "-x", "a b", "a$(x)"})
    void dbtHostileProjectDir(String path) {
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.setProjectDir(path)))).isInstanceOf(InternalException.class)
                .hasMessageContaining("options.project_dir");
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.setProfile(path)))).isInstanceOf(InternalException.class)
                .hasMessageContaining("options.profile");
    }

    @Test
    @DisplayName("dbt tiré de git : dépôt invalide et path sans objet refusés")
    void dbtRepository() {
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.getRepository().setUrl("http://git.example.com/r.git"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.url");
        assertThatThrownBy(() -> DbtGit.check(dbt(o -> o.getRepository().setPath("transform"))))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.path");
    }
}

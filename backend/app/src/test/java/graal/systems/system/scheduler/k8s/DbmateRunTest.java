package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.DbmateOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.Network;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Un run {@code dbmate} de bout en bout (ADR 0118) : {@code dbmate.run.sh.ftl} rendu par le MÊME modèle que la
 * production, puis joué dans l'image dbmate de la plateforme ({@value #DEFAULT_IMAGE}, propriété
 * {@code graal.test.dbmate.image}) contre un VRAI PostgreSQL (Testcontainers, réseau Docker dédié) : rootfs en lecture
 * seule, {@code /tmp} en tmpfs, dépôt monté en lecture seule là où l'init-container {@code git-clone} l'aurait cloné,
 * identité de l'image, {@code DATABASE_URL} dans l'environnement (le cas « env du job », sans liaison). Sauté sans
 * Docker ou sans l'image (CI Tekton, comme {@link DltRunTest}). Couvre : migrations appliquées, deuxième passe
 * idempotente, script {@code after}, code de sortie (échec d'une migration, échec de {@code after}).
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class DbmateRunTest {

    static final String DEFAULT_IMAGE = "graal-rt-test/dbmate:2.37.0";
    private static final String POSTGRES = "registry.example.com/dockerhub-proxy/library/postgres:17";
    private static final String RUN_ID = "6c1d3f2e-7a4b-4c5d-9e8f-0a1b2c3d4e5f";
    private static final String COMMIT = "3f1c2a7d9e0b4c6a8f2e1d0c9b8a7f6e5d4c3b2a";

    private static Network network;
    private static PostgreSQLContainer postgres;

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    @TempDir
    Path dir;

    record Result(int exit, String output) {
        Map<String, Object> results() {
            return RunResults.parse(this.output).orElseThrow(() -> new AssertionError("pas de GRAAL_RUN_RESULTS :\n" + this.output));
        }
    }

    @BeforeAll
    static void startDatabase() {
        assumeTrue(dockerHasImage(image()), "Docker ou l'image " + image() + " absent (runtime-images/dbmate)");
        network = Network.newNetwork();
        postgres = new PostgreSQLContainer(DockerImageName.parse(POSTGRES).asCompatibleSubstituteFor("postgres"))
                .withNetwork(network).withNetworkAliases("pg").withDatabaseName("app").withUsername("app").withPassword("app-test");
        postgres.start();
    }

    @AfterAll
    static void stopDatabase() {
        if (postgres != null) {
            postgres.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    private static String image() {
        return System.getProperty("graal.test.dbmate.image", DEFAULT_IMAGE);
    }

    private static boolean dockerHasImage(String image) {
        try {
            Process p = new ProcessBuilder("docker", "image", "inspect", "--format", "{{.Id}}", image).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** {@code dbmate.run.sh} rendu : le MÊME modèle que {@code KubernetesJobSchedulerAdapter.preDbmate}. */
    private String render(Consumer<DbmateOptions> setup) {
        DbmateOptions options = (DbmateOptions) TemplateModels.options("dbmate");
        setup.accept(options);
        Job job = TemplateModels.job(options);
        job.setParameters(List.of());
        Map<String, Object> root = TemplateModels.prepared(job);
        JobRun run = (JobRun) root.get("run");
        run.setParameters(List.of());
        return this.renderer.renderFromTemplateAsString("dbmate.run.sh.ftl", root);
    }

    private static void write(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    /** Le dépôt « cloné » : {@code repo/.git}, deux migrations, le script {@code after}, le commit noté par l'init. */
    private Path workspace(String secondMigration, String afterScript) throws IOException {
        Path workspace = Files.createDirectories(this.dir.resolve("workspace"));
        Path repo = Files.createDirectories(workspace.resolve("repo"));
        Files.createDirectories(repo.resolve(".git"));
        Files.writeString(repo.resolve(".git/HEAD"), COMMIT + "\n");
        Path migrations = repo.resolve("database/migrations");
        write(migrations.resolve("20261101000000_clients.sql"), """
                -- migrate:up
                CREATE TABLE clients (id integer PRIMARY KEY, nom text NOT NULL);
                INSERT INTO clients VALUES (1, 'a'), (2, 'b');

                -- migrate:down
                DROP TABLE clients;
                """);
        write(migrations.resolve("20261102000000_commandes.sql"), secondMigration);
        write(repo.resolve("database/scripts/apply_role_passwords.py"), afterScript);
        Files.writeString(workspace.resolve(".graal-git-commit"), COMMIT + "\n");
        return workspace;
    }

    private static final String GOOD_SECOND = """
            -- migrate:up
            CREATE TABLE commandes (id integer PRIMARY KEY, client integer REFERENCES clients(id));
            INSERT INTO commandes VALUES (10, 1);

            -- migrate:down
            DROP TABLE commandes;
            """;

    /** Le script du client : idempotent, lit DATABASE_URL de l'environnement. */
    private static final String AFTER_OK = """
            import os
            import psycopg

            with psycopg.connect(os.environ["DATABASE_URL"], autocommit=True) as cnx:
                cnx.execute("CREATE TABLE IF NOT EXISTS after_marker (passes integer NOT NULL)")
                cnx.execute("INSERT INTO after_marker VALUES (1)")
            print("after : marqueur posé")
            """;

    private static final String AFTER_FAIL = "import sys\nprint('after : échec voulu')\nsys.exit(5)\n";

    private void readableByAll() throws IOException {
        try (Stream<Path> paths = Files.walk(this.dir)) {
            for (Path p : paths.toList()) {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(Files.isDirectory(p) ? "rwxr-xr-x" : "rw-r--r--"));
            }
        }
    }

    private Result inImage(String runSh, Path workspace) throws Exception {
        Path script = this.dir.resolve("run.sh");
        Files.writeString(script, runSh, StandardCharsets.UTF_8);
        readableByAll();
        String url = "postgres://app:app-test@pg:5432/app?sslmode=disable";
        List<String> command = new ArrayList<>(List.of("docker", "run", "--rm", "--read-only", "--tmpfs", "/tmp",
                "--cap-drop=ALL", "--security-opt", "no-new-privileges", "--network", network.getId(),
                "-v", workspace + ":/workspace:ro", "-v", script + ":/opt/graal/run.sh:ro",
                "-e", "GRAAL_TENANT=tenant-a", "-e", "GRAAL_JOB=job-id", "-e", "GRAAL_RUN=" + RUN_ID,
                "-e", "DATABASE_URL=" + url,
                "--entrypoint", "bash", image(), "/opt/graal/run.sh"));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getOutputStream().close();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(300, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), out);
    }

    private static String sql(String statement) throws Exception {
        Container.ExecResult result = postgres.execInContainer("psql", "-U", "app", "-d", "app", "-tA", "-c", statement);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().trim();
    }

    private static void reset() throws Exception {
        sql("DROP SCHEMA public CASCADE; CREATE SCHEMA public");
    }

    private static final Consumer<DbmateOptions> UP = o -> {
        o.setMigrationsDir("database/migrations");
        o.setCommand("up");
        o.setAfter("database/scripts/apply_role_passwords.py");
        o.setPythonPath("database/scripts");
    };

    @Test
    @DisplayName("dbmate réel : migrations appliquées, after exécuté, deuxième passe idempotente, code de sortie 0")
    void migrationsAreAppliedThenASecondPassIsIdempotent() throws Exception {
        reset();
        Path workspace = workspace(GOOD_SECOND, AFTER_OK);
        String runSh = render(UP);

        Result first = inImage(runSh, workspace);
        assertThat(first.exit()).as(first.output()).isZero();
        assertThat(first.output()).contains("dbmate : dépôt " + COMMIT).contains("Applied: 20261101000000_clients.sql")
                .contains("Applied: 20261102000000_commandes.sql").contains("after : marqueur posé").contains("Exit with status 0");
        assertThat(first.results()).containsEntry("tool", "dbmate").containsEntry("command", "up").containsEntry("exit_code", 0)
                .containsEntry("status", "complete").containsEntry("applied", 2);
        assertThat(sql("SELECT count(*) FROM clients")).isEqualTo("2");
        assertThat(sql("SELECT count(*) FROM commandes")).isEqualTo("1");
        assertThat(sql("SELECT count(*) FROM schema_migrations")).isEqualTo("2");
        assertThat(sql("SELECT count(*) FROM after_marker")).isEqualTo("1");

        // Deuxième passe : rien à appliquer, les données ne bougent pas, `after` rejoue (idempotent), même code de sortie.
        Result second = inImage(runSh, workspace);
        assertThat(second.exit()).as(second.output()).isZero();
        assertThat(second.output()).doesNotContain("Applied: 2026").contains("after : marqueur posé");
        assertThat(second.results()).containsEntry("exit_code", 0).containsEntry("status", "complete").containsEntry("applied", 0);
        assertThat(sql("SELECT count(*) FROM clients")).isEqualTo("2");
        assertThat(sql("SELECT count(*) FROM schema_migrations")).isEqualTo("2");
        assertThat(sql("SELECT count(*) FROM after_marker")).isEqualTo("2");

        // status : lecture seule, rien d'appliqué, `after` jamais joué.
        Result status = inImage(render(o -> {
            UP.accept(o);
            o.setCommand("status");
            o.setAfter(null);
            o.setPythonPath(null);
        }), workspace);
        assertThat(status.exit()).as(status.output()).isZero();
        assertThat(status.results()).containsEntry("command", "status").containsEntry("applied", 2).containsEntry("pending", 0);
        assertThat(sql("SELECT count(*) FROM after_marker")).isEqualTo("2");
    }

    @Test
    @DisplayName("dbmate réel : une migration en échec fait échouer le run (code non nul), after n'est pas joué")
    void aFailingMigrationFailsTheRunAndSkipsAfter() throws Exception {
        reset();
        Path workspace = workspace("""
                -- migrate:up
                CREATE TABLE commandes (id integer PRIMARY KEY, client integer REFERENCES inexistante(id));

                -- migrate:down
                DROP TABLE commandes;
                """, AFTER_OK);
        Result result = inImage(render(UP), workspace);

        assertThat(result.exit()).as(result.output()).isNotZero();
        assertThat(result.output()).doesNotContain("after : marqueur posé");
        assertThat(result.results()).containsEntry("status", "failed").containsEntry("applied", 1);
        assertThat(result.results().get("exit_code")).isNotEqualTo(0);
        assertThat(sql("SELECT count(*) FROM schema_migrations")).isEqualTo("1");
    }

    @Test
    @DisplayName("dbmate réel : le code de sortie du script after est celui du run")
    void theAfterScriptExitCodeIsTheRunExitCode() throws Exception {
        reset();
        Result result = inImage(render(UP), workspace(GOOD_SECOND, AFTER_FAIL));

        assertThat(result.exit()).as(result.output()).isEqualTo(5);
        assertThat(result.output()).contains("after : échec voulu").contains("Exit with status 5");
        // les migrations, elles, sont bien appliquées : seul `after` échoue
        assertThat(result.results()).containsEntry("status", "complete").containsEntry("applied", 2);
        assertThat(sql("SELECT count(*) FROM schema_migrations")).isEqualTo("2");
    }
}

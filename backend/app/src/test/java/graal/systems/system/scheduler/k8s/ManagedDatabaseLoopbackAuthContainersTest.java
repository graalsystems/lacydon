package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Volume;
import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The LOOPBACK of a managed database pod (ADR 0100, addendum of 2026-11-12, follow-up): a {@code kubectl port-forward}
 * lands on 127.0.0.1 inside the pod, and the official PostgreSQL image's {@code pg_hba.conf} trusts it. Here, on the
 * production images ({@code registry.example.com/dockerhub-proxy/library/…}), run as uid 999 like the pod, with
 * what the RENDERED StatefulSet gives the database container (args, plain env, the {@code graal.systems/pg-hba}
 * annotation as the file the kubelet writes, init.sh):
 * <ul>
 *     <li>PostgreSQL, new volume: from inside the container, 127.0.0.1 and the Unix socket WITHOUT a password are refused,
 *     with it accepted; init.sh created {@code graal_ro} through the socket (scram), the {@code accounts} script creates
 *     {@code graal_migrate} (TCP, password), {@code pg_isready} (its readiness wait) answers, no rule other than scram;</li>
 *     <li>PostgreSQL, a volume of BEFORE (initialised by the image as it was rendered until now, trust on the loopback —
 *     measured: the passwordless connection PASSES, the test is not vacuous), restarted with the new pod spec: refused,
 *     same data, {@code graal_ro} and the superuser still log in with their passwords;</li>
 *     <li>MySQL 8.4 and MariaDB 11.4: no unlocked account without a password or by socket, root refused without a
 *     password over 127.0.0.1, ::1 and the socket — the finding does not apply, and an image that changes it turns this red.</li>
 * </ul>
 *
 * <p>Docker required: without a daemon the class is SKIPPED and says so ({@code disabledWithoutDocker}).</p>
 */
@org.testcontainers.junit.jupiter.Testcontainers(disabledWithoutDocker = true)
class ManagedDatabaseLoopbackAuthContainersTest {

    private static final String HARBOR = "registry.example.com/dockerhub-proxy/library/";
    private static final String DATA = "/var/lib/postgresql/data";
    private static final String READY = ".*database system is ready to accept connections.*";

    /** Alphanumeric, like {@code DataWarehouseManager.generatePassword} (drawn at random: nothing in git). */
    private static String password() {
        byte[] random = new byte[20];
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    /** What the rendered StatefulSet gives the PostgreSQL database container. */
    record PodSpec(List<String> args, Map<String, String> env, String hba) {
    }

    @SuppressWarnings("unchecked")
    static PodSpec renderedPostgresql() {
        Map<String, Object> model = ManagedDatabaseTemplateComplianceTest.adapter().model(TemplateModels.tenant(),
                ManagedDatabaseTemplateComplianceTest.dataWarehouse("postgresql"), TemplateModels.instanceTypes().get(TemplateModels.INSTANCE_TYPE),
                ManagedDatabaseTemplateComplianceTest.NAMESPACE, 1, false, true);
        Map<String, Object> sts = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions()))
                .load(new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("datawarehouse.statefulset.yaml.ftl", model));
        Map<String, Object> template = (Map<String, Object>) ((Map<String, Object>) sts.get("spec")).get("template");
        String hba = (String) ((Map<String, Object>) ((Map<String, Object>) template.get("metadata")).get("annotations"))
                .get(KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_ANNOTATION);
        Map<String, Object> database = ((List<Map<String, Object>>) ((Map<String, Object>) template.get("spec")).get("containers")).get(0);
        Map<String, String> env = new LinkedHashMap<>();
        ((List<Map<String, Object>>) database.get("env")).stream().filter(e -> e.containsKey("value"))
                .forEach(e -> env.put((String) e.get("name"), (String) e.get("value")));
        return new PodSpec((List<String>) database.get("args"), env, hba);
    }

    private static GenericContainer<?> postgres(List<String> args, Map<String, String> env, String hba, String volume, int readyLines) {
        GenericContainer<?> c = new GenericContainer<>(DockerImageName.parse(HARBOR + "postgres:17"))
                .withExposedPorts(5432)
                .withEnv(env)
                .withCopyToContainer(Transferable.of(KubernetesManagedDatabaseSchedulerAdapter.initScript("postgresql").getBytes(StandardCharsets.UTF_8), 0555),
                        "/docker-entrypoint-initdb.d/init.sh")
                .withCommand(args.toArray(String[]::new))
                .waitingFor(Wait.forLogMessage(READY, readyLines).withStartupTimeout(Duration.ofMinutes(2)))
                .withCreateContainerCmdModifier(cmd -> {
                    // uid 999, like the pod (runAsUser of the StatefulSet).
                    cmd.withUser("999:999");
                    if (volume != null) {
                        cmd.getHostConfig().withBinds(new Bind(volume, new Volume(DATA)));
                    }
                });
        if (hba != null) {
            c.withCopyToContainer(Transferable.of(hba.getBytes(StandardCharsets.US_ASCII), 0444),
                    KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
        }
        return c;
    }

    /** psql from INSIDE the container (where a port-forward lands), {@code -w}: never prompts, no password unless given. */
    private static Container.ExecResult psql(GenericContainer<?> db, String host, String user, String password) throws Exception {
        List<String> command = new ArrayList<>(List.of("env", "-u", "PGPASSWORD"));
        if (password != null) {
            command.add("PGPASSWORD=" + password);
        }
        command.addAll(List.of("psql", "-X", "-w", "-h", host, "-p", "5432", "-U", user, "-d", "graal", "-tAc", "SELECT current_user"));
        return db.execInContainer(command.toArray(String[]::new));
    }

    private static void assertRefusedWithoutPassword(GenericContainer<?> db, String host, String user) throws Exception {
        Container.ExecResult r = psql(db, host, user, null);
        assertThat(r.getExitCode()).as("%s@%s sans mot de passe : %s", user, host, r.getStdout()).isNotZero();
        assertThat(r.getStdout()).doesNotContain(user);
        assertThat(r.getStderr()).as("refus d'authentification, pas de connexion").contains("no password supplied");
    }

    private static String scalar(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            r.next();
            return r.getString(1);
        }
    }

    private static String url(GenericContainer<?> db) {
        return "jdbc:postgresql://" + db.getHost() + ":" + db.getMappedPort(5432) + "/graal";
    }

    @Test
    @DisplayName("PostgreSQL 17, base NEUVE au gabarit rendu : 127.0.0.1 et socket sans mot de passe REFUSÉS, avec acceptés ; graal_ro, graal_migrate, pg_isready verts ; aucune règle hors scram")
    void postgresqlNewVolume() throws Exception {
        PodSpec pod = renderedPostgresql();
        String superuser = password();
        String readOnly = password();
        Map<String, String> env = new LinkedHashMap<>(pod.env());
        env.put("POSTGRES_PASSWORD", superuser);
        env.put("GRAAL_RO_PASSWORD", readOnly);
        try (GenericContainer<?> db = postgres(pod.args(), env, pod.hba(), null, 2)) {
            db.start();
            for (String host : List.of("127.0.0.1", "/var/run/postgresql")) {
                assertRefusedWithoutPassword(db, host, "postgres");
                assertRefusedWithoutPassword(db, host, "graal_ro");
                assertThat(psql(db, host, "postgres", superuser).getStdout().strip()).as("%s avec mot de passe", host).isEqualTo("postgres");
            }
            Container.ExecResult wrong = psql(db, "127.0.0.1", "postgres", "faux");
            assertThat(wrong.getExitCode()).isNotZero();
            assertThat(wrong.getStderr()).contains("password authentication failed");
            // The readiness wait of the accounts container (pg_isready needs no login).
            assertThat(db.execInContainer("pg_isready", "-q", "-h", "127.0.0.1", "-p", "5432").getExitCode()).isZero();

            try (Connection admin = DriverManager.getConnection(url(db), "postgres", superuser)) {
                assertThat(scalar(admin, "SHOW hba_file")).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
                assertThat(scalar(admin, "SELECT count(*) FROM pg_hba_file_rules")).isEqualTo("4");
                assertThat(scalar(admin, "SELECT count(*) FROM pg_hba_file_rules WHERE auth_method <> 'scram-sha-256' OR error IS NOT NULL"))
                        .isEqualTo("0");
            }
            // The volume's own file (initdb with POSTGRES_INITDB_ARGS): no trust either.
            Container.ExecResult own = db.execInContainer("grep", "-cE", "^[^#].*trust", env.get("PGDATA") + "/pg_hba.conf");
            assertThat(own.getStdout().strip()).as("règles trust du pg_hba.conf du volume").isEqualTo("0");

            // graal_ro: created by init.sh through the socket (scram, PGPASSWORD of the entrypoint), still read-only.
            try (Connection ro = DriverManager.getConnection(url(db), "graal_ro", readOnly)) {
                assertThat(scalar(ro, "SELECT current_user")).isEqualTo("graal_ro");
                assertThat(scalar(ro, "SHOW default_transaction_read_only")).isEqualTo("on");
            }
            // The accounts container's script, as in the pod: graal_migrate posed through TCP 127.0.0.1 with the password.
            String migrate = password();
            db.copyFileToContainer(Transferable.of(KubernetesManagedDatabaseSchedulerAdapter.accountsReconcileScript("postgresql")), "/tmp/accounts.sh");
            Container.ExecResult accounts = db.execInContainer("env", "GRAAL_MIGRATE_PASSWORD=" + migrate, "POSTGRES_USER=postgres",
                    "POSTGRES_PASSWORD=" + superuser, "POSTGRES_DB=graal", "bash", "/tmp/accounts.sh");
            assertThat(accounts.getExitCode()).as("accounts : %s %s", accounts.getStdout(), accounts.getStderr()).isZero();
            assertThat(accounts.getStdout()).contains("compte graal_migrate pose");
            try (Connection m = DriverManager.getConnection(url(db), "graal_migrate", migrate); Statement s = m.createStatement()) {
                s.execute("CREATE TABLE preuve(id int)");
                s.execute("INSERT INTO preuve VALUES (1)");
                assertThat(scalar(m, "SELECT count(*) FROM preuve")).isEqualTo("1");
            }
            assertRefusedWithoutPassword(db, "127.0.0.1", "graal_migrate");
        }
    }

    @Test
    @DisplayName("PostgreSQL 17, base d'AVANT (volume initialisé en trust) : sans mot de passe ACCEPTÉ avant (constat), REFUSÉ après le nouveau gabarit ; mêmes données, comptes avec mot de passe verts")
    void postgresqlVolumeOfBefore() throws Exception {
        PodSpec pod = renderedPostgresql();
        String superuser = password();
        String readOnly = password();
        Map<String, String> env = new LinkedHashMap<>(pod.env());
        env.put("POSTGRES_PASSWORD", superuser);
        env.put("GRAAL_RO_PASSWORD", readOnly);
        // As the pod was rendered until now: no hba_file, no POSTGRES_INITDB_ARGS.
        Map<String, String> before = new LinkedHashMap<>(env);
        before.remove("POSTGRES_INITDB_ARGS");
        String volume = "graal-hba-preuve-" + UUID.randomUUID();
        DockerClient docker = DockerClientFactory.instance().client();
        docker.createVolumeCmd().withName(volume).exec();
        try {
            try (GenericContainer<?> old = postgres(List.of("postgres"), before, null, volume, 2)) {
                old.start();
                Container.ExecResult open = psql(old, "127.0.0.1", "postgres", null);
                assertThat(open.getStdout().strip()).as("constat : la boucle locale de l'image officielle fait confiance (%s)", open.getStderr())
                        .isEqualTo("postgres");
                try (Connection admin = DriverManager.getConnection(url(old), "postgres", superuser); Statement s = admin.createStatement()) {
                    s.execute("CREATE TABLE donnees_d_avant(id int)");
                    s.execute("INSERT INTO donnees_d_avant VALUES (42)");
                }
                // A clean stop (Testcontainers kills): the next server starts without recovery.
                docker.stopContainerCmd(old.getContainerId()).withTimeout(30).exec();
            }
            try (GenericContainer<?> fixed = postgres(pod.args(), env, pod.hba(), volume, 1)) {
                fixed.start();
                assertThat(fixed.getLogs()).contains("Skipping initialization");
                for (String host : List.of("127.0.0.1", "/var/run/postgresql")) {
                    assertRefusedWithoutPassword(fixed, host, "postgres");
                    assertRefusedWithoutPassword(fixed, host, "graal_ro");
                }
                // The volume's file still trusts (it is not rewritten): the server no longer reads it.
                Container.ExecResult own = fixed.execInContainer("grep", "-cE", "^host[[:space:]]+all[[:space:]].*127\\.0\\.0\\.1/32[[:space:]]+trust",
                        env.get("PGDATA") + "/pg_hba.conf");
                assertThat(own.getStdout().strip()).as("le fichier du volume n'est pas réécrit (%s)", own.getStderr()).isEqualTo("1");
                try (Connection admin = DriverManager.getConnection(url(fixed), "postgres", superuser)) {
                    assertThat(scalar(admin, "SHOW hba_file")).isEqualTo(KubernetesManagedDatabaseSchedulerAdapter.PG_HBA_PATH + "/pg_hba.conf");
                    assertThat(scalar(admin, "SELECT id FROM donnees_d_avant")).isEqualTo("42");
                }
                try (Connection ro = DriverManager.getConnection(url(fixed), "graal_ro", readOnly)) {
                    assertThat(scalar(ro, "SELECT count(*) FROM donnees_d_avant")).isEqualTo("1");
                }
            }
        } finally {
            docker.removeVolumeCmd(volume).exec();
        }
    }

    private static GenericContainer<?> mysqlFamily(String image, String prefix, String rootPassword) {
        return new GenericContainer<>(DockerImageName.parse(HARBOR + image))
                .withEnv(Map.of(prefix + "_ROOT_PASSWORD", rootPassword, prefix + "_DATABASE", "graal"))
                .withExposedPorts(3306)
                .waitingFor(Wait.forLogMessage(".*port: 3306.*", 1).withStartupTimeout(Duration.ofMinutes(3)))
                .withCreateContainerCmdModifier(cmd -> cmd.withUser("999:999"));
    }

    private static void rootRefusedWithoutPassword(GenericContainer<?> db, String client, String... tls) throws Exception {
        for (List<String> where : List.of(List.of("--protocol=TCP", "-h127.0.0.1"), List.of("--protocol=TCP", "-h::1"), List.of("--protocol=SOCKET"))) {
            List<String> command = new ArrayList<>(List.of("env", "-u", "MYSQL_PWD", client));
            command.addAll(where);
            command.addAll(List.of(tls));
            command.addAll(List.of("-uroot", "-N", "-e", "SELECT CURRENT_USER()"));
            Container.ExecResult r = db.execInContainer(command.toArray(String[]::new));
            assertThat(r.getExitCode()).as("%s root sans mot de passe %s : %s", client, where, r.getStdout()).isNotZero();
            assertThat(r.getStderr()).as("%s %s", client, where).contains("Access denied");
        }
    }

    @Test
    @DisplayName("MySQL 8.4 : aucun compte ouvert sans mot de passe ni par socket ; root refusé sans mot de passe sur 127.0.0.1, ::1 et la socket")
    void mysqlHasNoPasswordlessAccount() throws Exception {
        String root = password();
        try (GenericContainer<?> db = mysqlFamily("mysql:8.4", "MYSQL", root)) {
            db.start();
            rootRefusedWithoutPassword(db, "mysql");
            try (Connection c = DriverManager.getConnection("jdbc:mariadb://" + db.getHost() + ":" + db.getMappedPort(3306)
                    + "/graal?allowPublicKeyRetrieval=true&sslMode=trust", "root", root)) {
                assertThat(scalar(c, "SELECT count(*) FROM mysql.user WHERE account_locked = 'N'"
                        + " AND (authentication_string = '' OR plugin IN ('auth_socket', 'unix_socket'))")).isEqualTo("0");
                assertThat(scalar(c, "SELECT count(*) FROM information_schema.plugins WHERE plugin_name IN ('auth_socket', 'unix_socket')"))
                        .isEqualTo("0");
            }
        }
    }

    @Test
    @DisplayName("MariaDB 11.4 : aucun compte ouvert sans mot de passe ni par unix_socket ; root refusé sans mot de passe sur 127.0.0.1, ::1 et la socket")
    void mariadbHasNoPasswordlessAccount() throws Exception {
        String root = password();
        try (GenericContainer<?> db = mysqlFamily("mariadb:11.4", "MARIADB", root)) {
            db.start();
            rootRefusedWithoutPassword(db, "mariadb", "--skip-ssl");
            try (Connection c = DriverManager.getConnection("jdbc:mariadb://" + db.getHost() + ":" + db.getMappedPort(3306)
                    + "/graal?sslMode=trust", "root", root);
                 Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT user, host, priv FROM mysql.global_priv")) {
                List<String> open = new ArrayList<>();
                while (r.next()) {
                    String priv = r.getString("priv").replace(" ", "");
                    boolean locked = priv.contains("\"account_locked\":true") || priv.contains("\"account_locked\":1");
                    boolean noPassword = priv.contains("\"authentication_string\":\"\"") || !priv.contains("\"authentication_string\"");
                    boolean socket = priv.contains("unix_socket") || priv.contains("auth_socket");
                    if (!locked && (noPassword || socket)) {
                        open.add(r.getString("user") + "@" + r.getString("host") + " " + priv);
                    }
                }
                assertThat(open).as("comptes ouverts sans mot de passe ou par socket").isEmpty();
            }
        }
    }
}

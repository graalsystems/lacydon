package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.scheduler.k8s.KubernetesManagedDatabaseSchedulerAdapter;
import graal.systems.system.scheduler.k8s.RunNetworkPolicies;
import graal.systems.system.scheduler.k8s.SelfSignedCertificate;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.LocalPortForward;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0100, follow-up of lot 1, on a REAL cluster (k3d, namespace PSA restricted): a managed PostgreSQL, MySQL and
 * MariaDB deployed by the real adapter under the {@code graal-scheduler} Role (+ statefulsets, persistentvolumeclaims)
 * ONLY, then:
 * <ul>
 *     <li>graal-api's JDBC path ({@link ExternalJdbc#connect}: URL, properties, {@link ExternalJdbc#pinned} verify-full
 *     against the certificate of the row) through a port-forward — the Service name resolves to the forward by the
 *     JDK hosts file ({@code -Djdk.net.hosts.file}, set by the smoke script); the TLS session is read in SQL
 *     ({@code pg_stat_ssl}, {@code Ssl_cipher});</li>
 *     <li>another certificate with the same names is REFUSED (the pin, not just the name, is verified);</li>
 *     <li>in-cluster clients of the engine's own image: verify-full (both SAN forms), require, and for PostgreSQL
 *     disable (TLS offered, not imposed);</li>
 *     <li>(PostgreSQL) the migration of a warehouse of lot 1: TLS removed from the StatefulSet as lot 1 rendered it, then
 *     {@code enableTls} — rollout, the same volume, verify-full;</li>
 *     <li>the pod's LOOPBACK (addendum of 2026-11-12, follow-up): through a port-forward, which lands on 127.0.0.1 in the
 *     pod, the superuser and {@code graal_ro} WITHOUT a password are refused (the three engines); (PostgreSQL) a database
 *     of before the platform's {@code pg_hba.conf} — volume file back to the image's trust, pod rendered without
 *     {@code hba_file} — reproduces the finding, then the adapter's {@code start}: rollout, refused, same volume.</li>
 * </ul>
 *
 * <p>SKIPPED without {@code GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG}: run by {@code dev/smoke/entrepots-tls-k3d.sh}, which
 * creates the namespace, the Role, the token, the hosts file, and deletes everything afterwards.</p>
 */
@Slf4j
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG", matches = ".+")
class ManagedDatabaseTlsK3dLiveTest {

    private static final String TENANT = "k3d-preuve";
    private static final String DATABASE = "graal";

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String image(String engine) {
        return switch (engine) {
            case "postgresql" -> env("GRAAL_TEST_K3D_POSTGRES_IMAGE", "registry.example.com/dockerhub-proxy/library/postgres:17");
            case "mysql" -> env("GRAAL_TEST_K3D_MYSQL_IMAGE", "registry.example.com/dockerhub-proxy/library/mysql:8.4");
            default -> env("GRAAL_TEST_K3D_MARIADB_IMAGE", "registry.example.com/dockerhub-proxy/library/mariadb:11.4");
        };
    }

    private static KubernetesClient client(String env) throws Exception {
        String kubeconfig = Files.readString(Path.of(System.getenv(env)), StandardCharsets.UTF_8);
        return new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build();
    }

    /** The adapter, as graal-api builds it, acting with the scheduler's token only. */
    @SuppressWarnings("unchecked")
    private static KubernetesManagedDatabaseSchedulerAdapter adapter(KubernetesClient scheduler, String namespace) {
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        Mockito.when(factory.usingKubeClient(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(inv ->
                Mono.fromCallable(() -> ((Function<KubernetesClient, Object>) inv.getArgument(1)).apply(scheduler)));
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("k3d-preuve");
        infrastructure.setType("private");
        infrastructure.setTarget(target);
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        Mockito.when(infrastructures.findInfrastructureById(ArgumentMatchers.any(), ArgumentMatchers.eq("k3d-preuve"))).thenReturn(Mono.just(infrastructure));
        InstanceType small = new InstanceType();
        small.setId("k3d-small");
        small.setCpus(1);
        small.setMemory(DataSize.ofMegabytes(1024));
        InstanceTypeManagerInputPort instanceTypes = Mockito.mock(InstanceTypeManagerInputPort.class);
        Mockito.when(instanceTypes.findInstanceTypes(ArgumentMatchers.any())).thenReturn(Flux.just(small));
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        return new KubernetesManagedDatabaseSchedulerAdapter(factory, new FreemarkerRenderer(java.util.Optional.empty()), infrastructures,
                instanceTypes, namespaces, RunNetworkPolicies.defaults(), image("postgresql"), image("mysql"), image("mariadb"));
    }

    private static DataWarehouse warehouse(String engine) {
        Supplier<? extends ExternalDataWarehouseOptions> type = switch (engine) {
            case "postgresql" -> PostgreSQLOptions::new;
            case "mysql" -> MySQLOptions::new;
            default -> MariaDBOptions::new;
        };
        ExternalDataWarehouseOptions options = type.get();
        options.setInstanceType("k3d-small");
        // k3d only: local-path is node-local storage, refused by the quota of the paved road (ADR 0100 §2).
        options.setStorageClass(env("GRAAL_TEST_K3D_STORAGE_CLASS", "local-path"));
        options.setStorageSize("1Gi");
        DataWarehouse dw = new DataWarehouse();
        dw.setId(UUID.randomUUID().toString());
        dw.setName("tls-" + engine);
        dw.setType("managed");
        dw.setInfrastructureId("k3d-preuve");
        dw.setOptions(options);
        return dw;
    }

    private static String randomPassword() {
        byte[] random = new byte[20];
        new SecureRandom().nextBytes(random);
        return HexFormat.of().formatHex(random);
    }

    @Test
    @DisplayName("k3d : PostgreSQL géré en TLS — verify-full épinglé (graal-api et client du cluster), require et disable acceptés, autre certificat refusé, migration du lot 1")
    void postgresql() throws Exception {
        run("postgresql");
    }

    @Test
    @DisplayName("k3d : MySQL géré en TLS — verify-full épinglé (graal-api et client du cluster), require accepté, autre certificat refusé")
    void mysql() throws Exception {
        run("mysql");
    }

    @Test
    @DisplayName("k3d : MariaDB géré en TLS — verify-full épinglé (graal-api et client du cluster), require accepté, autre certificat refusé")
    void mariadb() throws Exception {
        run("mariadb");
    }

    private void run(String engine) throws Exception {
        String namespace = System.getenv("GRAAL_TEST_K3D_NAMESPACE");
        try (KubernetesClient scheduler = client("GRAAL_TEST_K3D_SCHEDULER_KUBECONFIG");
             KubernetesClient admin = client("GRAAL_TEST_K3D_ADMIN_KUBECONFIG")) {
            KubernetesManagedDatabaseSchedulerAdapter adapter = adapter(scheduler, namespace);
            Tenant tenant = new Tenant();
            tenant.setId(TENANT);
            DataWarehouse dw = warehouse(engine);
            String password = randomPassword();
            String readOnly = randomPassword();
            String migration = randomPassword();
            adapter.prepare(tenant, dw).block(Duration.ofSeconds(30));
            adapter.create(tenant, dw, password, readOnly, migration).block(Duration.ofMinutes(2));
            ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
            String host = options.getHost();
            String name = host.substring(0, host.indexOf('.'));
            String pem = options.getTlsCertificate();
            assertThat(pem).startsWith("-----BEGIN CERTIFICATE-----");
            log.info("k3d : {} géré {} créé dans {}, hôte {}, certificat posé dans la ligne", engine, name, namespace, host);
            try {
                awaitReady(admin, namespace, name);
                StatefulSet sts = admin.apps().statefulSets().inNamespace(namespace).withName(name).get();
                log.info("k3d : {} prêt ; volume tls en {} (octal), fsGroup {}", engine,
                        Integer.toOctalString(sts.getSpec().getTemplate().getSpec().getVolumes().stream()
                                .filter(v -> "tls".equals(v.getName())).findFirst().orElseThrow().getSecret().getDefaultMode()),
                        sts.getSpec().getTemplate().getSpec().getSecurityContext().getFsGroup());

                // 1. graal-api's JDBC path, pinned, through a port-forward.
                Map<String, String> pinned = throughGraalApi(admin, namespace, name, dw, readOnly, pem);
                log.info("k3d : {} par le chemin JDBC de graal-api (verify-full épinglé) : {}", engine, pinned);
                assertThat(pinned.get("user")).startsWith("graal_ro");
                assertThat(pinned.get("tls")).isIn("t", "true", "TLS");
                // Another certificate for the SAME names: refused — the pin is checked, not only the name.
                // (The Service name first: the CN takes the first name of at most 64 characters, RFC 5280.)
                String other = SelfSignedCertificate.generate(List.of(name, host, host + ".cluster.local"), Instant.now()).certificatePem();
                assertThatThrownBy(() -> throughGraalApi(admin, namespace, name, dw, readOnly, other)).isInstanceOf(InternalException.class);
                log.info("k3d : {} : un autre certificat aux mêmes noms est refusé", engine);

                // 1a. The pod's loopback (addendum of 2026-11-12, follow-up): a port-forward lands on 127.0.0.1 in the pod;
                // without a password, the superuser and graal_ro are refused (PostgreSQL: the platform's pg_hba.conf).
                String superuser = "postgresql".equals(engine) ? "postgres" : "root";
                for (String user : List.of(superuser, "graal_ro")) {
                    String outcome = withoutPassword(admin, namespace, name, dw, user);
                    log.info("k3d : {} : port-forward, {} sans mot de passe : {}", engine, user, outcome);
                    // An authentication refusal, not a broken forward.
                    assertThat(outcome).as("%s sans mot de passe par port-forward", user).startsWith("refused").containsAnyOf("password", "Access denied");
                }

                // 1b. The migration account (ADR 0100, addendum of 2026-11-12), reconciled by the accounts container.
                Map<String, String> migrate = asMigrationAccount(admin, namespace, name, dw, migration);
                log.info("k3d : {} : compte de migration posé par le conteneur accounts : {}", engine, migrate);
                assertThat(migrate).containsEntry("user", "graal_migrate").containsEntry("rows", "1").containsEntry("create-role", "refused");

                // 2. In-cluster clients of the engine's own image, labelled as members.
                Map<String, String> inCluster = inCluster(admin, namespace, name, engine, host, pem);
                log.info("k3d : {} depuis un pod client du namespace : {}", engine, inCluster);
                if ("postgresql".equals(engine)) {
                    assertThat(inCluster).containsEntry("verify-full", "t").containsEntry("verify-full-cluster-local", "t")
                            .containsEntry("require", "t").containsEntry("disable", "f");
                } else {
                    assertThat(inCluster.get("verify-full")).as("Ssl_cipher en verify-full").isNotBlank().isNotEqualTo("NONE");
                    assertThat(inCluster.get("verify-full-cluster-local")).isNotBlank().isNotEqualTo("NONE");
                    assertThat(inCluster.get("require")).isNotBlank().isNotEqualTo("NONE");
                }

                // 3. The warehouse of lot 1 (PostgreSQL: the state of a managed warehouse adopted from an existing cluster).
                if ("postgresql".equals(engine)) {
                    migrateFromLotOne(adapter, admin, tenant, dw, namespace, name, readOnly);
                    // enableTls kept the accounts container (its Secret is ours): the account still writes.
                    assertThat(asMigrationAccount(admin, namespace, name, dw, migration)).containsEntry("user", "graal_migrate");
                }
                // 4. A database of BEFORE the migration account (2026-10-30 → 2026-11-12): accounts container and Secret
                // removed as they were rendered then, then the start's enableMigrationAccount — rollout, new password.
                adoptMigrationAccount(adapter, admin, tenant, dw, namespace, name, migration);
                // 5. (PostgreSQL) A database of BEFORE the platform's pg_hba.conf: its volume's own file trusting the
                // loopback, the pod rendered without hba_file — then the adapter's start: rollout, refused, same volume.
                if ("postgresql".equals(engine)) {
                    // The certificate of the ROW: migrateFromLotOne's enableTls replaced the one of the creation.
                    adoptPlatformHba(adapter, admin, tenant, dw, namespace, name, password, readOnly, options.getTlsCertificate());
                }
            } finally {
                adapter.delete(tenant, dw, true).block(Duration.ofMinutes(1));
                awaitGone(admin, namespace, name);
                log.info("k3d : démontage : plus aucun objet {} dans {}", name, namespace);
            }
        }
    }

    /**
     * Lot 1 rendered no args, no tls volume, and had no tls Secret: put the StatefulSet back in that state (as the
     * administrator), check the plain connection, then the start's migration ({@code enableTls}): rollout, verify-full.
     */
    private void migrateFromLotOne(KubernetesManagedDatabaseSchedulerAdapter adapter, KubernetesClient admin, Tenant tenant, DataWarehouse dw,
                                   String namespace, String name, String readOnly) throws Exception {
        String volume = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        admin.apps().statefulSets().inNamespace(namespace).withName(name).edit(sts -> {
            var spec = sts.getSpec().getTemplate().getSpec();
            spec.getContainers().get(0).setArgs(List.of());
            spec.getContainers().get(0).getVolumeMounts().removeIf(m -> "tls".equals(m.getName()));
            spec.getVolumes().removeIf(v -> "tls".equals(v.getName()));
            return sts;
        });
        admin.secrets().inNamespace(namespace).withName(name + "-tls").delete();
        awaitRolledOut(admin, namespace, name);
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
        options.setTlsCertificate(null);
        options.setSslMode("disable");
        Map<String, String> plain = throughGraalApi(admin, namespace, name, dw, readOnly, null);
        log.info("k3d : entrepôt du lot 1 (sans TLS), chemin de graal-api sans épinglage : {}", plain);
        assertThat(plain.get("tls")).isIn("f", "false");

        String pem = adapter.enableTls(tenant, dw).block(Duration.ofMinutes(1));
        options.setTlsCertificate(pem);
        awaitRolledOut(admin, namespace, name);
        Map<String, String> after = throughGraalApi(admin, namespace, name, dw, readOnly, pem);
        log.info("k3d : après enableTls (le start de la migration) : {}", after);
        assertThat(after.get("tls")).isIn("t", "true");
        String volumeAfter = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        assertThat(volumeAfter).as("le même volume").isEqualTo(volume);
        log.info("k3d : migration du lot 1 : rollout, même volume {}, verify-full épinglé", volume);
    }

    private void adoptMigrationAccount(KubernetesManagedDatabaseSchedulerAdapter adapter, KubernetesClient admin, Tenant tenant, DataWarehouse dw,
                                       String namespace, String name, String oldPassword) throws Exception {
        String volume = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        admin.apps().statefulSets().inNamespace(namespace).withName(name).edit(sts -> {
            var spec = sts.getSpec().getTemplate().getSpec();
            spec.getContainers().removeIf(c -> "accounts".equals(c.getName()));
            spec.getVolumes().removeIf(v -> "accounts-tmp".equals(v.getName()));
            return sts;
        });
        admin.secrets().inNamespace(namespace).withName(name + "-migrate").delete();
        awaitRolledOut(admin, namespace, name);
        String fresh = randomPassword();
        String kept = adapter.enableMigrationAccount(tenant, dw, fresh).block(Duration.ofMinutes(1));
        assertThat(kept).isEqualTo(fresh);
        awaitRolledOut(admin, namespace, name);
        Map<String, String> after = asMigrationAccount(admin, namespace, name, dw, fresh);
        log.info("k3d : base d'avant le compte de migration, après enableMigrationAccount : {}", after);
        assertThat(after).containsEntry("user", "graal_migrate");
        // The role existed in the data with the old password: the accounts container re-aligned it on the new Secret.
        if (dw.getOptions() instanceof PostgreSQLOptions) {
            // From a client pod of the namespace (network path, scram)...
            String host = ((ExternalDataWarehouseOptions) dw.getOptions()).getHost();
            String out = probe(admin, namespace, "client-migrate", name, image("postgresql"),
                    psqlAs("new", host, fresh) + psqlAs("old", host, oldPassword), "");
            log.info("k3d : postgresql, compte de migration depuis un pod du namespace : {}", out.strip().replace('\n', ' '));
            assertThat(out).contains("new=graal_migrate").doesNotContain("old=graal_migrate");
        }
        // ...and through the port-forward, which lands on 127.0.0.1 in the pod: before the platform's pg_hba.conf the
        // official image trusted it and PostgreSQL accepted the OLD password (measured on k3d on 2026-11-12); refused now.
        assertThatThrownBy(() -> asMigrationAccount(admin, namespace, name, dw, oldPassword, 1)).isInstanceOf(java.sql.SQLException.class);
        String volumeAfter = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        assertThat(volumeAfter).as("le même volume").isEqualTo(volume);
        log.info("k3d : compte de migration posé sur une base d'avant lui : rollout, même volume {}, ancien mot de passe refusé", volume);
    }

    /** What the official image's initdb writes (the volume of a database created before the platform's pg_hba.conf). */
    private static final String IMAGE_DEFAULT_HBA = """
            local   all             all                                     trust
            host    all             all             127.0.0.1/32            trust
            host    all             all             ::1/128                 trust
            local   replication     all                                     trust
            host    replication     all             127.0.0.1/32            trust
            host    replication     all             ::1/128                 trust
            host all all all scram-sha-256
            """;

    /**
     * A PostgreSQL of before the platform's pg_hba.conf (2026-10-30 → this fix): its volume's file written back to the
     * image's default (trust on the socket and the loopback — this volume was initialised with POSTGRES_INITDB_ARGS), the
     * pod template as it was rendered then (no annotation, no hba volume, no hba_file, no POSTGRES_INITDB_ARGS). The
     * finding is reproduced (the superuser WITHOUT a password through the port-forward), then the adapter's START —
     * what POST /datawarehouses/{id}/start calls last —: rollout, refused, same volume, every account with its password.
     */
    private void adoptPlatformHba(KubernetesManagedDatabaseSchedulerAdapter adapter, KubernetesClient admin, Tenant tenant, DataWarehouse dw,
                                  String namespace, String name, String superuser, String readOnly, String pem) throws Exception {
        String volume = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        execIn(admin, namespace, name + "-0", "database", "printf '%s' \"$1\" > \"$PGDATA/pg_hba.conf\"", IMAGE_DEFAULT_HBA);
        admin.apps().statefulSets().inNamespace(namespace).withName(name).edit(sts -> {
            var template = sts.getSpec().getTemplate();
            template.getMetadata().setAnnotations(null);
            var spec = template.getSpec();
            spec.getVolumes().removeIf(v -> "hba".equals(v.getName()));
            var database = spec.getContainers().get(0);
            database.getVolumeMounts().removeIf(m -> "hba".equals(m.getName()));
            database.getEnv().removeIf(e -> "POSTGRES_INITDB_ARGS".equals(e.getName()));
            List<String> args = new java.util.ArrayList<>(database.getArgs());
            int at = args.indexOf("hba_file=/etc/graal-hba/pg_hba.conf");
            args.remove(at);
            args.remove(at - 1);
            database.setArgs(args);
            return sts;
        });
        awaitRolledOut(admin, namespace, name);
        String before = withoutPassword(admin, namespace, name, dw, "postgres");
        log.info("k3d : postgresql d'avant le pg_hba.conf de la plateforme, port-forward, postgres sans mot de passe : {}", before);
        assertThat(before).as("constat reproduit : la boucle locale du volume fait confiance").isEqualTo("accepted:postgres");

        adapter.start(tenant, dw).block(Duration.ofMinutes(1));
        awaitRolledOut(admin, namespace, name);
        StatefulSet sts = admin.apps().statefulSets().inNamespace(namespace).withName(name).get();
        assertThat(sts.getSpec().getTemplate().getMetadata().getAnnotations()).containsKey("graal.systems/pg-hba");
        assertThat(sts.getSpec().getTemplate().getSpec().getContainers()).extracting(c -> c.getName()).containsExactly("database", "accounts");
        for (String user : List.of("postgres", "graal_ro", "graal_migrate")) {
            String after = withoutPassword(admin, namespace, name, dw, user);
            log.info("k3d : après le start, port-forward, {} sans mot de passe : {}", user, after);
            assertThat(after).as("%s sans mot de passe après le start", user).startsWith("refused").contains("password");
        }
        // With their passwords: the superuser by the port-forward, graal_ro by graal-api's pinned path, TLS kept.
        try (LocalPortForward forward = admin.services().inNamespace(namespace).withName(name).portForward(5432);
             Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + forward.getLocalPort() + "/" + DATABASE + "?sslmode=require",
                     "postgres", superuser);
             Statement s = c.createStatement()) {
            assertThat(single(s, "SHOW hba_file")).isEqualTo("/etc/graal-hba/pg_hba.conf");
            assertThat(single(s, "SELECT count(*) FROM pg_hba_file_rules WHERE auth_method <> 'scram-sha-256' OR error IS NOT NULL")).isEqualTo("0");
        }
        Map<String, String> pinned = throughGraalApi(admin, namespace, name, dw, readOnly, pem);
        log.info("k3d : après le start, graal_ro par le chemin de graal-api (verify-full épinglé) : {}", pinned);
        assertThat(pinned.get("user")).isEqualTo("graal_ro");
        assertThat(pinned.get("tls")).isIn("t", "true");
        String volumeAfter = admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(c -> c.getMetadata().getName().contains(name)).findFirst().orElseThrow().getSpec().getVolumeName();
        assertThat(volumeAfter).as("le même volume").isEqualTo(volume);
        log.info("k3d : pg_hba.conf de la plateforme posé par le start sur une base d'avant : rollout, même volume {}, sans mot de passe refusé", volume);
    }

    /** {@code sh -c script _ arg} in a container of the pod (administrator), exit 0 required. */
    private static void execIn(KubernetesClient admin, String namespace, String pod, String container, String script, String arg) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        try (io.fabric8.kubernetes.client.dsl.ExecWatch watch = admin.pods().inNamespace(namespace).withName(pod).inContainer(container)
                .writingOutput(out).writingError(err).exec("sh", "-c", script, "_", arg)) {
            Integer code = watch.exitCode().get(60, TimeUnit.SECONDS);
            assertThat(code).as("exec %s : %s %s", pod, out, err).isZero();
        }
    }

    /**
     * Through a port-forward (it lands on the pod's loopback), {@code user} WITHOUT a password: "accepted:&lt;current
     * user&gt;" or "refused:&lt;message&gt;". The driver gets no password property at all.
     */
    private static String withoutPassword(KubernetesClient admin, String namespace, String name, DataWarehouse dw, String user) throws Exception {
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
        boolean postgres = options instanceof PostgreSQLOptions;
        java.util.Properties properties = new java.util.Properties();
        properties.setProperty("user", user);
        try (LocalPortForward forward = admin.services().inNamespace(namespace).withName(name).portForward(options.getPort())) {
            String url = postgres
                    ? "jdbc:postgresql://127.0.0.1:" + forward.getLocalPort() + "/" + DATABASE + "?sslmode=require"
                    : "jdbc:mariadb://127.0.0.1:" + forward.getLocalPort() + "/" + DATABASE + "?sslMode=trust&allowPublicKeyRetrieval=true";
            try (Connection c = DriverManager.getConnection(url, properties); Statement s = c.createStatement()) {
                return "accepted:" + single(s, postgres ? "SELECT current_user" : "SELECT SUBSTRING_INDEX(CURRENT_USER(), '@', 1)");
            } catch (java.sql.SQLException e) {
                return "refused:" + e.getMessage();
            }
        }
    }

    /** psql as graal_migrate with {@code password} (a random test value), retried ~40 s; "<check>=<current_user or ERR …>". */
    private static String psqlAs(String check, String host, String password) {
        return "i=0; while :; do v=$(PGPASSWORD='" + password + "' psql \"host=" + host + " port=5432 dbname=" + DATABASE
                + " user=graal_migrate sslmode=require connect_timeout=5\" -tAc 'SELECT current_user' 2>/tmp/err); "
                + "[ -n \"$v\" ] || [ $i -ge 7 ] && break; i=$((i+1)); sleep 5; done; "
                + "echo \"" + check + "=${v:-ERR $(tail -c 200 /tmp/err | tr '\\n' ' ')}\"; ";
    }

    private static Map<String, String> asMigrationAccount(KubernetesClient admin, String namespace, String name, DataWarehouse dw,
                                                          String password) throws Exception {
        return asMigrationAccount(admin, namespace, name, dw, password, 30);
    }

    /**
     * As {@code graal_migrate}, through a port-forward (TLS without verification: graal-api's pinned path is graal_ro's):
     * create a table, write, count; CREATE ROLE / CREATE USER refused. Retried: the accounts container reconciles the
     * account a few seconds after the server is up.
     */
    private static Map<String, String> asMigrationAccount(KubernetesClient admin, String namespace, String name, DataWarehouse dw,
                                                          String password, int attempts) throws Exception {
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
        boolean postgres = options instanceof PostgreSQLOptions;
        try (LocalPortForward forward = admin.services().inNamespace(namespace).withName(name).portForward(options.getPort())) {
            String url = postgres
                    ? "jdbc:postgresql://127.0.0.1:" + forward.getLocalPort() + "/" + DATABASE + "?sslmode=require"
                    : "jdbc:mariadb://127.0.0.1:" + forward.getLocalPort() + "/" + DATABASE + "?sslMode=trust&allowPublicKeyRetrieval=true";
            java.sql.SQLException last = null;
            for (int i = 0; i < attempts; i++) {
                try (Connection c = DriverManager.getConnection(url, "graal_migrate", password); Statement s = c.createStatement()) {
                    String table = "preuve_" + Long.toHexString(System.nanoTime());
                    s.execute("CREATE TABLE " + table + " (id int)");
                    s.execute("INSERT INTO " + table + " VALUES (1)");
                    Map<String, String> out = new LinkedHashMap<>();
                    out.put("user", single(s, postgres ? "SELECT current_user" : "SELECT SUBSTRING_INDEX(CURRENT_USER(), '@', 1)"));
                    out.put("rows", single(s, "SELECT count(*) FROM " + table));
                    try {
                        s.execute(postgres ? "CREATE ROLE pirate LOGIN" : "CREATE USER 'pirate'@'%' IDENTIFIED BY 'x'");
                        out.put("create-role", "ALLOWED");
                    } catch (java.sql.SQLException refused) {
                        out.put("create-role", "refused");
                    }
                    return out;
                } catch (java.sql.SQLException e) {
                    last = e;
                    TimeUnit.SECONDS.sleep(3);
                }
            }
            throw last;
        }
    }

    /**
     * {@link ExternalJdbc#connect} as graal-api calls it (managed destination policy, pinned certificate), the port being
     * the forward's and the Service name resolving to 127.0.0.1 through the JDK hosts file. The policy itself is given a
     * cluster address (it refuses loopback, as it must): only the driver's resolution is redirected.
     */
    private static Map<String, String> throughGraalApi(KubernetesClient admin, String namespace, String name, DataWarehouse dw,
                                                       String readOnly, String pem) throws Exception {
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dw.getOptions();
        int servicePort = options.getPort();
        mapToLoopback(options.getHost());
        JdbcDataWarehouseSqlAdapter sql = new JdbcDataWarehouseSqlAdapter("", "", "", "iceberg", "", "graal-api", "trino", 60);
        ExternalJdbc.Resolver cluster = h -> new InetAddress[]{InetAddress.getByAddress(h, new byte[]{10, 43, 0, 99})};
        try (LocalPortForward forward = admin.services().inNamespace(namespace).withName(name).portForward(servicePort)) {
            options.setPort(forward.getLocalPort());
            try (Connection c = ExternalJdbc.connect(dw.getId(), options, "graal_ro", readOnly, cluster, DriverManager::getConnection,
                    sql.policyFor(dw), pem);
                 Statement s = c.createStatement()) {
                Map<String, String> out = new LinkedHashMap<>();
                if (options instanceof PostgreSQLOptions) {
                    out.put("user", single(s, "SELECT current_user"));
                    out.put("tls", single(s, "SELECT ssl::text FROM pg_stat_ssl WHERE pid = pg_backend_pid()").substring(0, 1));
                    out.put("version", single(s, "SELECT version FROM pg_stat_ssl WHERE pid = pg_backend_pid()"));
                } else {
                    out.put("user", single(s, "SELECT CURRENT_USER()"));
                    try (ResultSet rs = s.executeQuery("SHOW SESSION STATUS LIKE 'Ssl_cipher'")) {
                        String cipher = rs.next() ? rs.getString(2) : "";
                        out.put("tls", cipher == null || cipher.isBlank() ? "f" : "TLS");
                        out.put("cipher", cipher);
                    }
                }
                return out;
            } finally {
                options.setPort(servicePort);
            }
        }
    }

    private static String single(Statement s, String query) throws Exception {
        try (ResultSet rs = s.executeQuery(query)) {
            assertThat(rs.next()).as(query).isTrue();
            return rs.getString(1);
        }
    }

    private static void mapToLoopback(String host) throws Exception {
        String file = System.getProperty("jdk.net.hosts.file");
        assertThat(file).as("-Djdk.net.hosts.file (JAVA_TOOL_OPTIONS of the smoke script)").isNotBlank();
        Path path = Path.of(file);
        if (!Files.readString(path).contains(" " + host + "\n")) {
            Files.writeString(path, "127.0.0.1 " + host + "\n", StandardOpenOption.APPEND);
        }
    }

    /** One client pod per check, of the engine's own image, member of the warehouse; "<check>=<value>" lines. */
    private static Map<String, String> inCluster(KubernetesClient admin, String namespace, String name, String engine, String host,
                                                 String pem) throws InterruptedException {
        String longHost = host + ".cluster.local";
        String script;
        if ("postgresql".equals(engine)) {
            String q = "SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()";
            script = "printf '%s' \"$CA\" > /tmp/ca.pem; "
                    + psql("verify-full", host, "sslmode=verify-full sslrootcert=/tmp/ca.pem", q)
                    + psql("verify-full-cluster-local", longHost, "sslmode=verify-full sslrootcert=/tmp/ca.pem", q)
                    + psql("require", host, "sslmode=require", q)
                    + psql("disable", host, "sslmode=disable", q);
        } else {
            String client = "mysql".equals(engine) ? "mysql" : "mariadb";
            String verify = "mysql".equals(engine) ? "--ssl-mode=VERIFY_IDENTITY --ssl-ca=/tmp/ca.pem" : "--ssl --ssl-verify-server-cert --ssl-ca=/tmp/ca.pem";
            String require = "mysql".equals(engine) ? "--ssl-mode=REQUIRED" : "--ssl --skip-ssl-verify-server-cert";
            script = "printf '%s' \"$CA\" > /tmp/ca.pem; export MYSQL_PWD=\"$RO\"; "
                    + my("verify-full", client, host, verify)
                    + my("verify-full-cluster-local", client, longHost, verify)
                    + my("require", client, host, require);
        }
        String out = probe(admin, namespace, "client-" + engine, name, image(engine), script, pem);
        Map<String, String> results = new LinkedHashMap<>();
        out.lines().filter(l -> l.contains("=") && !l.startsWith(" ")).forEach(l -> results.put(l.substring(0, l.indexOf('=')), l.substring(l.indexOf('=') + 1).trim()));
        return results;
    }

    /** Retried ~40 s: the NetworkPolicy controller of k3s admits a NEW pod a few seconds after it starts. */
    private static String psql(String check, String host, String ssl, String query) {
        return "i=0; while :; do v=$(PGPASSWORD=\"$RO\" psql \"host=" + host + " port=5432 dbname=" + DATABASE + " user=graal_ro " + ssl
                + " connect_timeout=5\" -tAc \"" + query + "\" 2>/tmp/err); [ -n \"$v\" ] || [ $i -ge 7 ] && break; i=$((i+1)); sleep 5; done; "
                + "echo \"" + check + "=${v:-ERR $(tail -c 300 /tmp/err | tr '\\n' ' ')}\"; ";
    }

    private static String my(String check, String client, String host, String ssl) {
        return "i=0; while :; do v=$(" + client + " -h " + host + " -P 3306 -u graal_ro " + ssl
                + " --connect-timeout=5 -N -B -e \"SHOW SESSION STATUS LIKE 'Ssl_cipher'\" " + DATABASE + " 2>/tmp/err | cut -f2); "
                + "[ -n \"$v\" ] || [ $i -ge 7 ] && break; i=$((i+1)); sleep 5; done; "
                + "echo \"" + check + "=${v:-ERR $(tail -c 300 /tmp/err | tr '\\n' ' ')}\"; ";
    }

    private static String probe(KubernetesClient admin, String namespace, String podName, String name, String image, String script,
                                String pem) throws InterruptedException {
        Pod pod = new PodBuilder()
                .withNewMetadata().withName(podName).withNamespace(namespace)
                .withLabels(Map.of("tenant_id", TENANT, "graal.systems/datawarehouse-client", name)).endMetadata()
                .withNewSpec()
                .withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(999L).withRunAsGroup(999L)
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewContainer().withName("client").withImage(image).withImagePullPolicy("IfNotPresent")
                .withCommand("sh", "-c", script)
                .withEnv(new EnvVarBuilder().withName("CA").withValue(pem).build(),
                        new EnvVarBuilder().withName("HOME").withValue("/tmp").build(),
                        new EnvVarBuilder().withName("RO").withNewValueFrom().withNewSecretKeyRef("ro-password", name + "-auth", false)
                                .endValueFrom().build())
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToLimits("cpu", new Quantity("200m")).addToLimits("memory", new Quantity("128Mi")).endResources()
                .endContainer()
                .endSpec().build();
        admin.pods().inNamespace(namespace).resource(pod).create();
        try {
            Instant deadline = Instant.now().plus(Duration.ofMinutes(4));
            while (Instant.now().isBefore(deadline)) {
                Pod p = admin.pods().inNamespace(namespace).withName(podName).get();
                String phase = p == null || p.getStatus() == null ? null : p.getStatus().getPhase();
                if ("Succeeded".equals(phase) || "Failed".equals(phase)) {
                    return admin.pods().inNamespace(namespace).withName(podName).getLog();
                }
                TimeUnit.SECONDS.sleep(2);
            }
            throw new AssertionError("client pod " + podName + " did not finish");
        } finally {
            admin.pods().inNamespace(namespace).withName(podName).delete();
            awaitPodGone(admin, namespace, podName);
        }
    }

    private static void awaitPodGone(KubernetesClient admin, String namespace, String podName) throws InterruptedException {
        for (int i = 0; i < 60 && admin.pods().inNamespace(namespace).withName(podName).get() != null; i++) {
            TimeUnit.SECONDS.sleep(1);
        }
    }

    private static void awaitReady(KubernetesClient admin, String namespace, String name) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(Integer.parseInt(env("GRAAL_TEST_K3D_WAIT_MINUTES", "8"))));
        while (Instant.now().isBefore(deadline)) {
            StatefulSet sts = admin.apps().statefulSets().inNamespace(namespace).withName(name).get();
            if (sts != null && sts.getStatus() != null && Integer.valueOf(1).equals(sts.getStatus().getReadyReplicas())) {
                return;
            }
            TimeUnit.SECONDS.sleep(3);
        }
        admin.pods().inNamespace(namespace).list().getItems().stream().filter(p -> p.getMetadata().getName().startsWith(name))
                .forEach(p -> log.error("k3d : pod {} : {}", p.getMetadata().getName(), p.getStatus()));
        throw new AssertionError(name + " not ready");
    }

    /** The StatefulSet's pod is the one of its current revision, and ready. */
    private static void awaitRolledOut(KubernetesClient admin, String namespace, String name) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(5));
        while (Instant.now().isBefore(deadline)) {
            StatefulSet sts = admin.apps().statefulSets().inNamespace(namespace).withName(name).get();
            var status = sts.getStatus();
            if (status != null && sts.getMetadata().getGeneration().equals(status.getObservedGeneration())
                    && status.getUpdateRevision() != null && status.getUpdateRevision().equals(status.getCurrentRevision())
                    && Integer.valueOf(1).equals(status.getReadyReplicas()) && Integer.valueOf(1).equals(status.getUpdatedReplicas())) {
                return;
            }
            TimeUnit.SECONDS.sleep(3);
        }
        throw new AssertionError(name + " not rolled out");
    }

    private static void awaitGone(KubernetesClient admin, String namespace, String name) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofMinutes(2));
        while (Instant.now().isBefore(deadline)) {
            boolean gone = admin.apps().statefulSets().inNamespace(namespace).withName(name).get() == null
                    && admin.services().inNamespace(namespace).withName(name).get() == null
                    && admin.network().v1().networkPolicies().inNamespace(namespace).withName(name).get() == null
                    && admin.secrets().inNamespace(namespace).list().getItems().stream().noneMatch(s -> s.getMetadata().getName().startsWith(name))
                    && admin.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream().noneMatch(c -> c.getMetadata().getName().contains(name))
                    && admin.pods().inNamespace(namespace).list().getItems().stream().noneMatch(p -> p.getMetadata().getName().startsWith(name));
            if (gone) {
                return;
            }
            TimeUnit.SECONDS.sleep(3);
        }
        throw new AssertionError("objects of " + name + " still present");
    }
}

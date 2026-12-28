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
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.Infrastructure;
import graal.systems.system.InstanceType;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.ManagedDatabaseSchedulerAdapter;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeletionPropagation;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The MANAGED {@code postgresql}, {@code mysql} and {@code mariadb} warehouses (ADR 0100, lot 1): a
 * StatefulSet of ONE replica, its ClusterIP Service, its ingress NetworkPolicy and the password Secret, in
 * the namespace of the tenant's TRUSTED infrastructure. Never in {@code graal-run} (rule 9: no Secret), never
 * in the platform namespace nor in {@code kube-*}: {@link RelayedWorkloads#managedDatabaseRefusal}, named
 * {@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}.
 *
 * <p>The data lives in a volumeClaimTemplate with the {@code Retain} policy: stopping (0 replicas) or
 * deleting the warehouse keeps it, only {@code purge} removes the volumes. Images
 * ({@code graal.datawarehouse.managed.images.*}) WITHOUT a default (DP-1, 2026-11-12): empty, the database
 * answers 501 {@code datawarehouse.managed-image}; never Docker Hub by default. If the operator names their
 * registries ({@code graal.datawarehouse.managed.image-registries}, mirror of their admission rule), an image
 * outside these registries also answers 501. The password is generated and sealed by the manager; here it
 * only arrives to be placed in the namespace Secret, owned by the StatefulSet.</p>
 */
@Slf4j
@Service
public class KubernetesManagedDatabaseSchedulerAdapter implements ManagedDatabaseSchedulerAdapter {

    /** Property of the registries from which the images of managed databases and dedicated engines must come. */
    static final String IMAGE_REGISTRIES = "graal.datawarehouse.managed.image-registries";

    /** Returned by {@link #upgrade} when the Zalando OPERATOR does the upgrade: nothing to follow on graal's side. */
    static final String UPGRADE_DELEGATED = "upgrading";

    static final String POSTGRESQL = "postgresql";
    static final String MYSQL = "mysql";
    static final String MARIADB = "mariadb";

    static final String DEFAULT_DATABASE = "graal";
    static final String DEFAULT_STORAGE_SIZE = "10Gi";
    static final long FLOOR_MEMORY_MI = 512;

    static final Pattern STORAGE_SIZE = Pattern.compile("^[1-9][0-9]{0,5}(Mi|Gi|Ti)$");
    static final Pattern STORAGE_CLASS = Pattern.compile("^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$");
    static final Pattern DATABASE = Pattern.compile("^[A-Za-z0-9_]{1,63}$");

    private static final Set<String> FAILED_REASONS = Set.of(
            "CrashLoopBackOff", "ImagePullBackOff", "ErrImagePull", "CreateContainerConfigError", "InvalidImageName");

    private final KubernetesClientFactory kubernetesClientFactory;
    private final FreemarkerRenderer freemarkerRenderer;
    private final InfrastructureManagerInputPort infrastructureManagerInputPort;
    private final InstanceTypeManagerInputPort instanceTypeManagerInputPort;
    private final NamespaceUtils namespaceUtils;
    private final RunNetworkPolicies runNetworkPolicies;
    private final String postgresqlImage;
    private final String mysqlImage;
    private final String mariadbImage;
    /** Upper bound of storage_size (Kubernetes quantity), graal.datawarehouse.managed.max-storage. */
    private String maxStorage = "1Ti";
    /**
     * Registries from which a managed database image must come ({@value #IMAGE_REGISTRIES}); empty: no constraint
     * (DP-1, 2026-11-12; before, a hard-coded operator registry).
     */
    private List<String> imageRegistries = List.of();

    /** Namespace of the Zalando operator (ADR 0119): it reaches the pods of an adopted cluster on 8008 and 5432. */
    private String operatorNamespace = "postgres-operator";

    @Value("${graal.datawarehouse.managed.zalando.operator-namespace:postgres-operator}")
    void setOperatorNamespace(String operatorNamespace) {
        this.operatorNamespace = operatorNamespace;
    }

    /** Spilo image of an adopted cluster (ADR 0119), the source's; empty: the operator's. */
    private String spiloImage = "";

    @Value("${graal.datawarehouse.managed.zalando.spilo-image:}")
    void setSpiloImage(String spiloImage) {
        this.spiloImage = spiloImage;
    }

    /** Major version of an adopted cluster whose request does not give {@code adopt.source_version} (ADR 0119). */
    private String zalandoDefaultVersion = ZalandoAdoptedCluster.DEFAULT_VERSION;

    @Value("${graal.datawarehouse.managed.zalando.default-version:18}")
    void setZalandoDefaultVersion(String zalandoDefaultVersion) {
        this.zalandoDefaultVersion = zalandoDefaultVersion;
    }

    /** Maximum duration of the copy Job of a major upgrade (ADR 0100, addendum), in hours. */
    private long upgradeDeadlineHours = 12;

    @Value("${graal.datawarehouse.managed.upgrade.job-deadline-hours:12}")
    void setUpgradeDeadlineHours(long upgradeDeadlineHours) {
        this.upgradeDeadlineHours = Math.max(1, upgradeDeadlineHours);
    }

    @Value("${graal.datawarehouse.managed.max-storage:1Ti}")
    void setMaxStorage(String maxStorage) {
        this.maxStorage = maxStorage;
    }

    @Value("${" + IMAGE_REGISTRIES + ":}")
    public void setImageRegistries(String imageRegistries) {
        this.imageRegistries = graal.systems.system.ImageRegistryAllowlist.parse(imageRegistries);
    }

    @Autowired
    public KubernetesManagedDatabaseSchedulerAdapter(
            KubernetesClientFactory kubernetesClientFactory,
            FreemarkerRenderer freemarkerRenderer,
            InfrastructureManagerInputPort infrastructureManagerInputPort,
            InstanceTypeManagerInputPort instanceTypeManagerInputPort,
            NamespaceUtils namespaceUtils,
            RunNetworkPolicies runNetworkPolicies,
            @Value("${graal.datawarehouse.managed.images.postgresql:}") String postgresqlImage,
            @Value("${graal.datawarehouse.managed.images.mysql:}") String mysqlImage,
            @Value("${graal.datawarehouse.managed.images.mariadb:}") String mariadbImage) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.freemarkerRenderer = freemarkerRenderer;
        this.infrastructureManagerInputPort = infrastructureManagerInputPort;
        this.instanceTypeManagerInputPort = instanceTypeManagerInputPort;
        this.namespaceUtils = namespaceUtils;
        this.runNetworkPolicies = runNetworkPolicies;
        this.postgresqlImage = postgresqlImage;
        this.mysqlImage = mysqlImage;
        this.mariadbImage = mariadbImage;
    }

    // --- the model --------------------------------------------------------------------------------

    /** The engine of a managed warehouse, or {@code null}: it is neither postgresql, nor mysql, nor mariadb. */
    public static String engineOf(DataWarehouse dataWarehouse) {
        if (dataWarehouse.getOptions() instanceof PostgreSQLOptions) {
            return POSTGRESQL;
        } else if (dataWarehouse.getOptions() instanceof MySQLOptions) {
            return MYSQL;
        } else if (dataWarehouse.getOptions() instanceof MariaDBOptions) {
            return MARIADB;
        }
        return null;
    }

    /** The name of the StatefulSet, Service and NetworkPolicy: a letter first (DNS-1035), 43 characters. */
    static String resourceName(String dataWarehouseId) {
        return "dw-" + Utils.sig40(dataWarehouseId);
    }

    static String secretName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-auth";
    }

    /**
     * The TLS Secret (kubernetes.io/tls: {@code tls.crt}, {@code tls.key}), owned by the StatefulSet. A Secret of its own,
     * not a key of {@link #secretName}: the {@code graal-scheduler} Role grants no {@code patch} on secrets, so a warehouse
     * created before TLS gets it by CREATING this one ({@link #enableTls}).
     */
    static String tlsSecretName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-tls";
    }

    /**
     * The Secret of the MIGRATION account (key {@code password}), owned by the StatefulSet (ADR 0100, addendum of
     * 2026-11-12). A Secret of its own, like {@link #tlsSecretName}: the Role grants no {@code patch} on secrets, so a
     * database created before the account gets it by CREATING this one ({@link #enableMigrationAccount}).
     */
    static String migrationSecretName(String dataWarehouseId) {
        return resourceName(dataWarehouseId) + "-migrate";
    }

    /** Where the engine reads its certificate and key (read-only volume). */
    static final String TLS_PATH = "/etc/graal-tls";

    /** Where PostgreSQL reads the platform's {@code pg_hba.conf} ({@code -c hba_file=…}, read-only downwardAPI volume). */
    static final String PG_HBA_PATH = "/etc/graal-hba";

    /** The pod-template annotation the kubelet writes into {@link #PG_HBA_PATH}{@code /pg_hba.conf}; also the marker of {@link #start}. */
    static final String PG_HBA_ANNOTATION = "graal.systems/pg-hba";

    /** initdb of a NEW volume: no {@code trust} in its own pg_hba.conf either (defence in depth, {@code hba_file} wins). */
    static final String PG_INITDB_ARGS = "--auth-local=scram-sha-256 --auth-host=scram-sha-256";

    /**
     * The {@code pg_hba.conf} of a managed PostgreSQL (ADR 0100, addendum of 2026-11-12, follow-up): the official image's
     * file trusts the Unix socket and 127.0.0.1/::1, so a {@code kubectl port-forward} to the pod (it lands on the pod's
     * loopback) opened every account, {@code postgres} included, without a password. Here every connection — socket,
     * loopback, network — authenticates by scram-sha-256; no {@code trust}, no {@code peer}, no replication (the
     * {@code all} database keyword does not match {@code replication}). What depends on it inside the pod authenticates
     * already: the entrypoint exports {@code PGPASSWORD} for its temporary server and init.sh, the {@code accounts}
     * container sets {@code PGPASSWORD}, the probes are TCP sockets (no login). ASCII only: it is a pod annotation.
     */
    static String pgHbaConf() {
        return """
                # graal (ADR 0100): rendered by the platform, read through hba_file. No trust, no peer:
                # the Unix socket, the pod loopback (kubectl port-forward) and the network all need a password.
                local   all   all                  scram-sha-256
                host    all   all   127.0.0.1/32   scram-sha-256
                host    all   all   ::1/128        scram-sha-256
                host    all   all   all            scram-sha-256
                """;
    }

    static int portOf(String engine) {
        return POSTGRESQL.equals(engine) ? 5432 : 3306;
    }

    /** The superuser of the engine: deployment and admin only, never the warehouse's JDBC account. */
    static String adminUserOf(String engine) {
        return POSTGRESQL.equals(engine) ? "postgres" : "root";
    }

    /** The account graal-api reads with: created at init, read-only, never a superuser. */
    static final String READ_ONLY_USER = "graal_ro";

    static String usernameOf(String engine) {
        return READ_ONLY_USER;
    }

    /** The migration account: writes, never a superuser ({@link ManagedDatabaseSchedulerAdapter#MIGRATION_USER}). */
    static final String MIGRATION_USER = ManagedDatabaseSchedulerAdapter.MIGRATION_USER;

    /**
     * The reconciliation of the migration account, run by the {@code accounts} container of the pod at EVERY start (new
     * database, database created before the account, password re-aligned on the Secret): it waits for the server on the
     * pod's loopback (TCP: the temporary server of the image's first initialisation listens on its Unix socket only, so
     * the account is only touched once the real server is up), then creates the account if absent and RE-SETS its
     * attributes, password and grants — idempotent. It retries (every 5 s for 2 min, then every minute), never exits in
     * error: a missing migration account must not mark the database {@code failed} nor make its pod not ready.
     *
     * <p>Rights. postgresql: LOGIN, NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS, role settings reset;
     * CONNECT, TEMPORARY and CREATE on ITS database (it may create schemas there); USAGE and CREATE on {@code public}
     * (PostgreSQL 15+ no longer grants CREATE on {@code public} to PUBLIC). It owns what it creates; no
     * {@code pg_read_all_data} / {@code pg_write_all_data} (they span every database of the cluster), no right on objects
     * others created. mysql / mariadb: {@code ALL PRIVILEGES ON `<db>`.*} — database-level privileges only (no FILE,
     * SUPER, PROCESS, CREATE USER, no GRANT OPTION), nothing on another database.</p>
     *
     * <p>Secrets: the superuser's from the database container's variables (same Secret {@link #secretName}), the migration
     * one from {@code GRAAL_MIGRATE_PASSWORD} ({@link #migrationSecretName}); neither is in this text. Passwords are
     * alphanumeric (DataWarehouseManager.generatePassword, {@link #ownMigrationPassword}): safe inside the SQL quotes.</p>
     */
    static String accountsReconcileScript(String engine) {
        String body;
        if (POSTGRESQL.equals(engine)) {
            body = """
                    export PGPASSWORD="$POSTGRES_PASSWORD"
                    ready() { pg_isready -q -h 127.0.0.1 -p 5432 -U "$POSTGRES_USER" -d "$POSTGRES_DB"; }
                    reconcile() {
                      psql -X -q -v ON_ERROR_STOP=1 -v db="$POSTGRES_DB" \\
                        -h 127.0.0.1 -p 5432 -U "$POSTGRES_USER" -d "$POSTGRES_DB" <<'SQL'
                    SET search_path = pg_catalog, pg_temp;
                    SET log_statement = 'none';
                    SET log_min_error_statement = panic;
                    SET log_min_duration_statement = -1;
                    \\getenv mpass GRAAL_MIGRATE_PASSWORD
                    SELECT 'CREATE ROLE @USER@' WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = '@USER@')\\gexec
                    ALTER ROLE @USER@ WITH LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS PASSWORD :'mpass';
                    ALTER ROLE @USER@ RESET ALL;
                    SELECT format('REVOKE %I FROM @USER@ GRANTED BY %I CASCADE', g.rolname, gr.rolname)
                      FROM pg_auth_members m JOIN pg_roles g ON g.oid = m.roleid JOIN pg_roles u ON u.oid = m.member
                      JOIN pg_roles gr ON gr.oid = m.grantor WHERE u.rolname = '@USER@'\\gexec
                    GRANT CONNECT, TEMPORARY, CREATE ON DATABASE :"db" TO @USER@;
                    GRANT USAGE, CREATE ON SCHEMA public TO @USER@;
                    SQL
                    }
                    """;
        } else if (MYSQL.equals(engine)) {
            // TLS by default (PREFERRED, the server always has a certificate): caching_sha2_password's full
            // authentication refuses a clear TCP connection without the server's RSA key.
            body = """
                    export MYSQL_PWD="$MYSQL_ROOT_PASSWORD"
                    ready() { mysqladmin --protocol=TCP -h127.0.0.1 -P3306 -uroot --silent ping >/dev/null 2>&1; }
                    reconcile() {
                      # `_` and `%` are wildcards in a database-level GRANT: escaped, the grant names THIS database only.
                      local db="${MYSQL_DATABASE//_/\\\\_}"
                      mysql --protocol=TCP -h127.0.0.1 -P3306 -uroot <<SQL || return 1
                    CREATE USER IF NOT EXISTS '@USER@'@'%' IDENTIFIED BY '${GRAAL_MIGRATE_PASSWORD}';
                    ALTER USER '@USER@'@'%' IDENTIFIED BY '${GRAAL_MIGRATE_PASSWORD}';
                    REVOKE ALL PRIVILEGES, GRANT OPTION FROM '@USER@'@'%';
                    GRANT ALL PRIVILEGES ON \\`${db}\\`.* TO '@USER@'@'%';
                    SQL
                      # graal_ro of a database created before the escape (review of 2026-11-12): its SELECT re-aligned on
                      # THIS database only. Best effort: a missing graal_ro never blocks the migration account.
                      mysql --protocol=TCP -h127.0.0.1 -P3306 -uroot <<SQL || echo "graal: graal_ro not re-aligned" >&2
                    REVOKE ALL PRIVILEGES, GRANT OPTION FROM '@RO@'@'%';
                    GRANT SELECT ON \\`${db}\\`.* TO '@RO@'@'%';
                    SQL
                    }
                    """;
        } else {
            // Loopback of the pod, no TLS: the MariaDB 11.4+ client verifies the server's certificate by default.
            body = """
                    export MYSQL_PWD="$MARIADB_ROOT_PASSWORD"
                    ready() { mariadb-admin --protocol=TCP -h127.0.0.1 -P3306 -uroot --skip-ssl --silent ping >/dev/null 2>&1; }
                    reconcile() {
                      # `_` and `%` are wildcards in a database-level GRANT: escaped, the grant names THIS database only.
                      local db="${MARIADB_DATABASE//_/\\\\_}"
                      mariadb --protocol=TCP -h127.0.0.1 -P3306 -uroot --skip-ssl <<SQL || return 1
                    CREATE USER IF NOT EXISTS '@USER@'@'%' IDENTIFIED BY '${GRAAL_MIGRATE_PASSWORD}';
                    ALTER USER '@USER@'@'%' IDENTIFIED BY '${GRAAL_MIGRATE_PASSWORD}';
                    REVOKE ALL PRIVILEGES, GRANT OPTION FROM '@USER@'@'%';
                    GRANT ALL PRIVILEGES ON \\`${db}\\`.* TO '@USER@'@'%';
                    SQL
                      # graal_ro of a database created before the escape (review of 2026-11-12): its SELECT re-aligned on
                      # THIS database only. Best effort: a missing graal_ro never blocks the migration account.
                      mariadb --protocol=TCP -h127.0.0.1 -P3306 -uroot --skip-ssl <<SQL || echo "graal: graal_ro not re-aligned" >&2
                    REVOKE ALL PRIVILEGES, GRANT OPTION FROM '@RO@'@'%';
                    GRANT SELECT ON \\`${db}\\`.* TO '@RO@'@'%';
                    SQL
                    }
                    """;
        }
        return ("""
                set -uo pipefail
                trap 'exit 0' TERM INT
                """ + body + """
                attempt=0
                until ready && reconcile; do
                  attempt=$((attempt + 1))
                  if [ "$attempt" -eq 24 ]; then echo "graal: account @USER@ still not set up, retrying every minute" >&2; fi
                  if [ "$attempt" -lt 24 ]; then sleep 5 & wait $!; else sleep 60 & wait $!; fi
                done
                echo "graal: account @USER@ set up"
                """).replace("@USER@", MIGRATION_USER).replace("@RO@", READ_ONLY_USER);
    }

    /** The {@code accounts} container: the reconciliation, then it waits (TERM ends it at once, never after the grace period). */
    static String accountsContainerScript(String engine) {
        return accountsReconcileScript(engine) + "while :; do sleep 3600 & wait $!; done\n";
    }

    /** Label a pod must carry (with the tenant's tenant_id) to reach one warehouse. */
    static final String CLIENT_LABEL = "graal.systems/datawarehouse-client";

    /**
     * Init script run once by the official image (docker-entrypoint-initdb.d), mounted from the Secret: it creates the
     * read-only, non-superuser account. postgres: pg_read_all_data only (no pg_read_server_files, no
     * pg_execute_server_program, no BYPASSRLS); mysql/mariadb: SELECT on the warehouse database only (no FILE, no SUPER).
     */
    static String initScript(String engine) {
        if (POSTGRESQL.equals(engine)) {
            return """
                    #!/bin/bash
                    set -euo pipefail
                    psql -v ON_ERROR_STOP=1 -v ropass="$GRAAL_RO_PASSWORD" --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
                    CREATE ROLE %1$s LOGIN PASSWORD :'ropass' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS;
                    GRANT pg_read_all_data TO %1$s;
                    ALTER ROLE %1$s SET default_transaction_read_only = on;
                    SQL
                    """.formatted(READ_ONLY_USER);
        }
        String client = MYSQL.equals(engine) ? "mysql" : "mariadb";
        String root = MYSQL.equals(engine) ? "MYSQL_ROOT_PASSWORD" : "MARIADB_ROOT_PASSWORD";
        String db = MYSQL.equals(engine) ? "MYSQL_DATABASE" : "MARIADB_DATABASE";
        return """
                #!/bin/bash
                set -euo pipefail
                export MYSQL_PWD="$%2$s"
                # `_` is a wildcard in a database-level GRANT (review of 2026-11-12): escaped, THIS database only.
                db="${%4$s//_/\\\\_}"
                %1$s -uroot <<SQL
                CREATE USER '%3$s'@'%%' IDENTIFIED BY '${GRAAL_RO_PASSWORD}';
                GRANT SELECT ON \\`${db}\\`.* TO '%3$s'@'%%';
                SQL
                """.formatted(client, root, READ_ONLY_USER, db);
    }

    /**
     * Databases a managed warehouse may NOT be named after (review of 2026-11-12): the system databases of MySQL/MariaDB
     * (a grant on them is a grant on the grant tables, i.e. superuser) and PostgreSQL's templates. Case-insensitive.
     */
    static final Set<String> RESERVED_DATABASES = Set.of("mysql", "sys", "performance_schema", "information_schema",
            "template0", "template1");

    /** The database name check of {@link #prepare} and of every render that writes it into a script. */
    static String databaseRefusal(String database) {
        if (!DATABASE.matcher(database).matches()) {
            return "database must match " + DATABASE.pattern();
        }
        if (RESERVED_DATABASES.contains(database.toLowerCase(java.util.Locale.ROOT))) {
            return "database " + database + " is reserved";
        }
        return null;
    }

    static Map<String, String> labels(Tenant tenant, DataWarehouse dataWarehouse) {
        Map<String, String> labels = new HashMap<>();
        labels.put(KubernetesUtils.TENANT_ID, tenant.getId());
        labels.put(KubernetesUtils.DATAWAREHOUSE_ID, dataWarehouse.getId());
        return labels;
    }

    /** The host name as graal-api and the pods of the namespace reach it. */
    static String host(String name, String namespace) {
        return name + "." + namespace + ".svc";
    }

    String image(String engine) {
        String image = switch (engine) {
            case POSTGRESQL -> this.postgresqlImage;
            case MYSQL -> this.mysqlImage;
            default -> this.mariadbImage;
        };
        if (image == null || image.isBlank() || image.chars().anyMatch(c -> c <= ' ')
                || !graal.systems.system.ImageRegistryAllowlist.underAnyOrUnconstrained(image, this.imageRegistries)) {
            throw new FeatureDisabledException("datawarehouse.managed-image");
        }
        return image;
    }

    /** {@code 17} of {@code .../postgres:17}, without the digest if any; otherwise {@code null}. */
    static String versionOf(String image) {
        String noDigest = image.contains("@") ? image.substring(0, image.indexOf('@')) : image;
        int slash = noDigest.lastIndexOf('/');
        int colon = noDigest.lastIndexOf(':');
        return colon > slash ? noDigest.substring(colon + 1) : null;
    }

    /** The cores in Kubernetes format ({@code 2}, {@code 500m}). */
    static String cpu(InstanceType type) {
        double cpus = type.getCpus() <= 0 ? 1.0 : type.getCpus();
        long milli = Math.max(100, Math.round(cpus * 1000));
        return milli % 1000 == 0 ? Long.toString(milli / 1000) : milli + "m";
    }

    static long memoryMi(InstanceType type) {
        long mi = type.getMemory() == null ? FLOOR_MEMORY_MI : type.getMemory().toMegabytes();
        return Math.max(FLOOR_MEMORY_MI, mi);
    }

    Map<String, Object> model(Tenant tenant, DataWarehouse dataWarehouse, InstanceType instanceType, String namespace, int replicas) {
        return model(tenant, dataWarehouse, instanceType, namespace, replicas, true, true);
    }

    /** {@code tls} false: the StatefulSet of lot 1, without certificate nor migration account (tests of the migration only). */
    Map<String, Object> model(Tenant tenant, DataWarehouse dataWarehouse, InstanceType instanceType, String namespace, int replicas, boolean tls) {
        return model(tenant, dataWarehouse, instanceType, namespace, replicas, tls, tls);
    }

    /**
     * {@code migration} false: no {@code accounts} container (a database created before the migration account, until its
     * {@link #enableMigrationAccount}). A re-render renders what EXISTS: the TLS volume only if the TLS Secret is ours, the
     * {@code accounts} container only if the migration Secret is ours — a pod never cites a Secret that is not there.
     */
    Map<String, Object> model(Tenant tenant, DataWarehouse dataWarehouse, InstanceType instanceType, String namespace, int replicas,
                              boolean tls, boolean migration) {
        String engine = engineOf(dataWarehouse);
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dataWarehouse.getOptions();
        String name = resourceName(dataWarehouse.getId());
        Map<String, Object> root = new HashMap<>();
        root.put("tenant", tenant);
        root.put("dataWarehouse", dataWarehouse);
        root.put("engine", engine);
        root.put("name", name);
        root.put("namespace", namespace);
        root.put("secretName", secretName(dataWarehouse.getId()));
        if (tls) {
            root.put("tlsSecretName", tlsSecretName(dataWarehouse.getId()));
            root.put("tlsPath", TLS_PATH);
        }
        if (migration) {
            // The database name lands inside the SQL of the accounts script (MySQL backquotes): re-checked here, not only at
            // prepare (it does not change by PATCH, but a row written by hand must not reach the script).
            String refused = databaseRefusal(StringUtils.defaultIfBlank(options.getDatabase(), DEFAULT_DATABASE));
            if (refused != null) {
                throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(refused);
            }
            root.put("migrationSecretName", migrationSecretName(dataWarehouse.getId()));
            root.put("accountsScript", accountsContainerScript(engine));
        }
        if (POSTGRESQL.equals(engine)) {
            root.put("pgHba", pgHbaConf());
            root.put("pgHbaAnnotation", PG_HBA_ANNOTATION);
            root.put("pgHbaPath", PG_HBA_PATH);
            root.put("pgInitdbArgs", PG_INITDB_ARGS);
        }
        root.put("image", image(engine));
        root.put("replicas", replicas);
        root.put("port", portOf(engine));
        root.put("adminUser", adminUserOf(engine));
        root.put("username", usernameOf(engine));
        root.put("clientLabel", CLIENT_LABEL);
        root.put("database", StringUtils.defaultIfBlank(options.getDatabase(), DEFAULT_DATABASE));
        root.put("instanceType", instanceType.getId());
        root.put("cpu", cpu(instanceType));
        root.put("memoryMi", memoryMi(instanceType));
        root.put("storageSize", StringUtils.defaultIfBlank(options.getStorageSize(), DEFAULT_STORAGE_SIZE));
        if (StringUtils.isNotBlank(options.getStorageClass())) {
            root.put("storageClass", options.getStorageClass().trim());
        }
        root.put("podFsGroup", 999);
        root.put("runAsUser", 999);
        // Read-only root: proven for postgresql (emptyDir on /var/run/postgresql and /tmp). mysql and mariadb
        // write under their root at initialisation: writable as long as read-only is not proven.
        root.put("readOnlyRootFilesystem", true);
        root.put("dataPath", POSTGRESQL.equals(engine) ? "/var/lib/postgresql/data" : "/var/lib/mysql");
        root.put("runPath", POSTGRESQL.equals(engine) ? "/var/run/postgresql" : MYSQL.equals(engine) ? "/var/run/mysqld" : "/run/mysqld");
        // The tenant's RUNS (dlt, dbt, migrations) run in graal.run.namespace, not in the database's namespace.
        root.put("runNamespace", this.namespaceUtils.getRunNamespace(tenant));
        root.put("platformNamespace", this.runNetworkPolicies.platformNamespace());
        root.put("platformApiLabels", this.runNetworkPolicies.platformApiLabels());
        root.put("dnsNamespace", this.runNetworkPolicies.dnsNamespace());
        return root;
    }

    /** For tests: the model, without a cluster. */
    Map<String, Object> modelFor(Tenant tenant, DataWarehouse dataWarehouse, InstanceType instanceType, String namespace) {
        return model(tenant, dataWarehouse, instanceType, namespace, 1);
    }

    // --- the port ----------------------------------------------------------------------------------

    private Mono<KubernetesTarget> deployableTarget(Tenant tenant, DataWarehouse dataWarehouse) {
        if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
        }
        return this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())
                .switchIfEmpty(Mono.error(StandardErrorCodes.INFRASTRUCTURE_NOT_FOUND.wrapAsException(dataWarehouse.getInfrastructureId())))
                .flatMap(infrastructure -> {
                    Optional<graal.systems.core.InternalException> refused =
                            RelayedWorkloads.managedDatabaseRefusal(tenant, infrastructure, this.namespaceUtils);
                    if (refused.isPresent()) {
                        return Mono.error(refused.get());
                    }
                    return Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    @Override
    public Mono<Void> prepare(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdopted(dataWarehouse)) {
            return prepareAdopted(tenant, dataWarehouse);
        }
        String engine = engineOf(dataWarehouse);
        if (engine == null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("unsupported managed type"));
        }
        ExternalDataWarehouseOptions options = (ExternalDataWarehouseOptions) dataWarehouse.getOptions();
        String image;
        try {
            image = image(engine);
            String size = StringUtils.trimToNull(options.getStorageSize());
            if (size != null && !STORAGE_SIZE.matcher(size).matches()) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("storage_size", "a size such as 10Gi", size);
            }
            if (size != null && Quantity.parse(size).getNumericalAmount().compareTo(Quantity.parse(this.maxStorage).getNumericalAmount()) > 0) {
                throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("storage_size is above the limit of " + this.maxStorage);
            }
            String storageClass = StringUtils.trimToNull(options.getStorageClass());
            if (storageClass != null && !STORAGE_CLASS.matcher(storageClass).matches()) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("storage_class", "a storage class name", storageClass);
            }
            String database = StringUtils.trimToNull(options.getDatabase());
            String refused = database == null ? null : databaseRefusal(database);
            if (refused != null) {
                throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(refused);
            }
        } catch (RuntimeException e) {
            return Mono.error(e);
        }
        if (!this.runNetworkPolicies.isEnabled()) {
            // Without NetworkPolicy nothing isolates the database pod: refuse (501) rather than deploy it open.
            return Mono.error(new FeatureDisabledException("datawarehouse.managed-network-policy"));
        }
        String instanceType = StringUtils.trimToNull(options.getInstanceType());
        if (instanceType == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        // Volumes on Ceph RBD, never on node-local storage (local-path/hostPath hit the node disk I/O and space).
        // The infrastructure carries no storage class field yet, so storage_class is required for now; follow-up:
        // an operator-set storage class on the infrastructure, with storage_class as an override (ADR 0100 §2).
        if (StringUtils.trimToNull(options.getStorageClass()) == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("storage_class"));
        }
        return deployableTarget(tenant, dataWarehouse)
                .flatMap(target -> this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                        .flatMap(types -> types.containsKey(instanceType)
                                ? Mono.just(target)
                                : Mono.<KubernetesTarget>error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "instance_type", "a known instance type", instanceType))))
                .map(target -> {
                    // Everything the server decides: the user chooses neither the host, nor the port, nor the account.
                    String namespace = NamespaceUtils.targetNamespace(target);
                    options.setHost(host(resourceName(dataWarehouse.getId()), namespace));
                    options.setPort(portOf(engine));
                    options.setDatabase(StringUtils.defaultIfBlank(StringUtils.trimToNull(options.getDatabase()), DEFAULT_DATABASE));
                    options.setInstanceType(instanceType);
                    options.setStorageSize(StringUtils.defaultIfBlank(StringUtils.trimToNull(options.getStorageSize()), DEFAULT_STORAGE_SIZE));
                    options.setStorageClass(StringUtils.trimToNull(options.getStorageClass()));
                    dataWarehouse.setUsername(usernameOf(engine));
                    dataWarehouse.setVersion(versionOf(image));
                    return target;
                })
                .then();
    }

    @Override
    public Mono<DataWarehouse> create(Tenant tenant, DataWarehouse dataWarehouse, String password, String readOnlyPassword, String migrationPassword) {
        if (password == null || password.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("password"));
        }
        if (readOnlyPassword == null || readOnlyPassword.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("read_only_password"));
        }
        if (migrationPassword == null || migrationPassword.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("migration_password"));
        }
        return Mono.zip(deployableTarget(tenant, dataWarehouse),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    String instanceType = ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).getInstanceType();
                    InstanceType type = t2.getT2().get(instanceType);
                    if (type == null) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type", instanceType));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                        SelfSignedCertificate certificate = certificate(dataWarehouse.getId(), namespace);
                        deploy(client, namespace, model(tenant, dataWarehouse, type, namespace, 1), tenant, dataWarehouse, password,
                                readOnlyPassword, migrationPassword, certificate);
                        // Public: graal-api pins it (verify-full), a client of the tenant can too.
                        ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).setTlsCertificate(certificate.certificatePem());
                        return dataWarehouse;
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * The self-signed certificate of a managed database: every name its Service answers to in the SAN
     * ({@code <svc>.<ns>.svc} first, the host graal-api uses, then {@code <svc>}, {@code <svc>.<ns>},
     * {@code <svc>.<ns>.svc.cluster.local}), the same machinery as a dedicated Trino (lot 2).
     */
    static SelfSignedCertificate certificate(String dataWarehouseId, String namespace) {
        return SelfSignedCertificate.generate(KubernetesManagedSqlEngineSchedulerAdapter.dnsNames(resourceName(dataWarehouseId), namespace),
                java.time.Instant.now());
    }

    static Secret tlsSecret(String namespace, Tenant tenant, DataWarehouse dataWarehouse, io.fabric8.kubernetes.api.model.OwnerReference owner,
                            SelfSignedCertificate certificate) {
        return new SecretBuilder()
                .withNewMetadata()
                .withName(tlsSecretName(dataWarehouse.getId()))
                .withNamespace(namespace)
                .withLabels(labels(tenant, dataWarehouse))
                .withOwnerReferences(owner)
                .endMetadata()
                .withType("kubernetes.io/tls")
                .withData(Map.of(
                        "tls.crt", Base64.getEncoder().encodeToString(certificate.certificatePem().getBytes(StandardCharsets.US_ASCII)),
                        "tls.key", Base64.getEncoder().encodeToString(certificate.privateKeyPem().getBytes(StandardCharsets.US_ASCII))))
                .build();
    }

    static Secret migrationSecret(String namespace, Tenant tenant, DataWarehouse dataWarehouse, io.fabric8.kubernetes.api.model.OwnerReference owner,
                                  String migrationPassword) {
        return new SecretBuilder()
                .withNewMetadata()
                .withName(migrationSecretName(dataWarehouse.getId()))
                .withNamespace(namespace)
                .withLabels(labels(tenant, dataWarehouse))
                .withOwnerReferences(owner)
                .endMetadata()
                .withType("Opaque")
                .withData(Map.of("password", Base64.getEncoder().encodeToString(migrationPassword.getBytes(StandardCharsets.UTF_8))))
                .build();
    }

    static io.fabric8.kubernetes.api.model.OwnerReference ownerOf(StatefulSet statefulSet) {
        return new OwnerReferenceBuilder()
                .withApiVersion("apps/v1").withKind("StatefulSet")
                .withName(statefulSet.getMetadata().getName()).withUid(statefulSet.getMetadata().getUid()).build();
    }

    /**
     * StatefulSet, Service, NetworkPolicy, then the Secrets (owned by the StatefulSet, whose uid only exists
     * after its creation): passwords, migration account ({@code migrationPassword} absent: the warehouse from
     * before it, tests only), then TLS ({@code certificate} absent: the warehouse from before TLS, tests only). A
     * failure removes everything carrying the warehouse's labels, volumes included: nothing has any data yet.
     */
    void deploy(KubernetesClient client, String namespace, Map<String, Object> root, Tenant tenant, DataWarehouse dataWarehouse, String password,
                String readOnlyPassword, String migrationPassword, SelfSignedCertificate certificate) {
        try {
            StatefulSet toCreate = client.apps().statefulSets().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate("datawarehouse.statefulset.yaml.ftl", root)).item();
            StatefulSet created = client.apps().statefulSets().inNamespace(namespace).resource(toCreate).create();
            io.fabric8.kubernetes.api.model.OwnerReference owner = ownerOf(created);

            io.fabric8.kubernetes.api.model.Service service = client.services().inNamespace(namespace)
                    .load(this.freemarkerRenderer.renderFromTemplate("datawarehouse.service.yaml.ftl", root)).item();
            client.services().inNamespace(namespace).resource(service).create();

            NetworkPolicy policy = Serialization.unmarshal(
                    this.freemarkerRenderer.renderFromTemplateAsString("datawarehouse.network-policy.yaml.ftl", root), NetworkPolicy.class);
            policy.getMetadata().setOwnerReferences(List.of(owner));
            client.network().v1().networkPolicies().inNamespace(namespace).resource(policy).create();

            Secret secret = new SecretBuilder()
                    .withNewMetadata()
                    .withName(secretName(dataWarehouse.getId()))
                    .withNamespace(namespace)
                    .withLabels(labels(tenant, dataWarehouse))
                    .withOwnerReferences(owner)
                    .endMetadata()
                    .withType("Opaque")
                    .withData(Map.of(
                            "password", Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8)),
                            "ro-password", Base64.getEncoder().encodeToString(readOnlyPassword.getBytes(StandardCharsets.UTF_8)),
                            "init.sh", Base64.getEncoder().encodeToString(initScript(engineOf(dataWarehouse)).getBytes(StandardCharsets.UTF_8))))
                    .build();
            client.secrets().inNamespace(namespace).resource(secret).create();
            if (migrationPassword != null) {
                client.secrets().inNamespace(namespace).resource(migrationSecret(namespace, tenant, dataWarehouse, owner, migrationPassword)).create();
            }
            if (certificate != null) {
                client.secrets().inNamespace(namespace).resource(tlsSecret(namespace, tenant, dataWarehouse, owner, certificate)).create();
            }
        } catch (RuntimeException e) {
            log.error("Managed warehouse {}: incomplete deployment, its objects are removed", dataWarehouse.getId(), e);
            try {
                removeObjects(client, namespace, dataWarehouse.getId(), labels(tenant, dataWarehouse), true);
            } catch (RuntimeException cleanup) {
                log.error("Managed warehouse {}: cleanup impossible", dataWarehouse.getId(), cleanup);
            }
            throw e;
        }
    }

    /**
     * Removes the objects carrying the warehouse's labels; volumes only if {@code purge}. Secrets BY NAME:
     * the {@code graal-scheduler} Role does not grant {@code list} on secrets (a list by label returns 403
     * there); they also go with the StatefulSet that owns them.
     */
    static void removeObjects(KubernetesClient client, String namespace, String dataWarehouseId, Map<String, String> labels, boolean purge) {
        // List by label, then DELETE by name: a `withLabels().delete()` may be a deletecollection, a verb the
        // infrastructure Role (graal-scheduler) does not grant. list + delete are what it grants.
        for (StatefulSet s : client.apps().statefulSets().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.apps().statefulSets().inNamespace(namespace).withName(s.getMetadata().getName())
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
        }
        for (io.fabric8.kubernetes.api.model.batch.v1.Job job : client.batch().v1().jobs().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.batch().v1().jobs().inNamespace(namespace).withName(job.getMetadata().getName())
                    .withPropagationPolicy(DeletionPropagation.BACKGROUND).delete();
        }
        for (NetworkPolicy n : client.network().v1().networkPolicies().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.network().v1().networkPolicies().inNamespace(namespace).withName(n.getMetadata().getName()).delete();
        }
        for (io.fabric8.kubernetes.api.model.Service sv : client.services().inNamespace(namespace).withLabels(labels).list().getItems()) {
            client.services().inNamespace(namespace).withName(sv.getMetadata().getName()).delete();
        }
        for (String secret : List.of(secretName(dataWarehouseId), tlsSecretName(dataWarehouseId), migrationSecretName(dataWarehouseId))) {
            client.secrets().inNamespace(namespace).withName(secret).delete();
        }
        if (purge) {
            for (io.fabric8.kubernetes.api.model.PersistentVolumeClaim pvc : client.persistentVolumeClaims().inNamespace(namespace).withLabels(labels).list().getItems()) {
                client.persistentVolumeClaims().inNamespace(namespace).withName(pvc.getMetadata().getName()).delete();
            }
        }
    }

    /**
     * The cluster of an already created database, the rule of its creation REPLAYED before any call (security
     * review of #439): an infrastructure that has become untrusted, shared, or pointed at the runs namespace is
     * refused by name, graal-api does not reach it. Empty: no infrastructure (nothing was ever deployed).
     */
    private Mono<KubernetesTarget> existingTarget(Tenant tenant, DataWarehouse dataWarehouse) {
        return allowedTarget(tenant, dataWarehouse, Mono.defer(() ->
                this.infrastructureManagerInputPort.findInfrastructureById(tenant, dataWarehouse.getInfrastructureId())));
    }

    /** {@link #existingTarget} for what reads, stops or deletes the database. */
    private Mono<KubernetesTarget> targetInUse(Tenant tenant, DataWarehouse dataWarehouse) {
        return allowedTarget(tenant, dataWarehouse, Mono.defer(() ->
                InfrastructureInUse.find(this.infrastructureManagerInputPort, tenant, dataWarehouse.getInfrastructureId())));
    }

    private Mono<KubernetesTarget> allowedTarget(Tenant tenant, DataWarehouse dataWarehouse, Mono<Infrastructure> where) {
        if (StringUtils.isBlank(dataWarehouse.getInfrastructureId())) {
            return Mono.empty();
        }
        return where
                .flatMap(infrastructure -> {
                    Optional<graal.systems.core.InternalException> refused =
                            RelayedWorkloads.managedDatabaseRefusal(tenant, infrastructure, this.namespaceUtils);
                    return refused.isPresent() ? Mono.<KubernetesTarget>error(refused.get()) : Mono.just((KubernetesTarget) infrastructure.getTarget());
                });
    }

    /**
     * Deleting the row or reading a state never reaches a cluster that the rule now refuses: the objects stay
     * where they are (the tenant holds that cluster), the refusal is said once in WARN.
     */
    private Mono<KubernetesTarget> reachableTargetOrNothing(Tenant tenant, DataWarehouse dataWarehouse, String gesture) {
        return targetInUse(tenant, dataWarehouse)
                .onErrorResume(graal.systems.core.InternalException.class, e -> {
                    log.warn("Warehouse {}: {} without touching the cluster, infrastructure {} is no longer allowed ({})",
                            dataWarehouse.getId(), gesture, dataWarehouse.getInfrastructureId(), e.getMessage());
                    return Mono.empty();
                });
    }

    private Mono<Void> scale(Tenant tenant, DataWarehouse dataWarehouse, int replicas) {
        return (replicas == 0 ? targetInUse(tenant, dataWarehouse) : existingTarget(tenant, dataWarehouse))
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    // `replicas` by patch; `toList()` and not `count()`: Stream.count() of a list does NOT execute the map.
                    // By NAME, not through the resource of the listed element: the latter replays the version read at listing, and
                    // each retry of editWithRetry fell back to 409 during a rollout (the controller writes the status;
                    // measured on k3d on 2026-11-12, right after the re-rendering of pg_hba.conf by start).
                    return client.apps().statefulSets().inNamespace(namespace).withLabels(labels(tenant, dataWarehouse))
                            .list().getItems().stream()
                            .map(s -> editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(s.getMetadata().getName()), statefulSet -> {
                                statefulSet.getSpec().setReplicas(replicas);
                                return statefulSet;
                            }))
                            .toList()
                            .size();
                }).subscribeOn(Schedulers.boundedElastic()))
                .flatMap(count -> count == 0
                        ? Mono.<Void>error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))
                        : Mono.<Void>empty());
    }

    /**
     * {@inheritDoc}
     *
     * <p>PostgreSQL: a pod template rendered before the platform's {@code pg_hba.conf} (annotation {@link #PG_HBA_ANNOTATION}
     * absent or different — the volume's own file, {@code trust} on the loopback) is RE-RENDERED first, the TLS volume and
     * the {@code accounts} container only if their Secrets are ours, like {@link #enableTls}: the StatefulSet rolls its pod
     * once, the volume does not move. Up to date: nothing but the scale. MySQL / MariaDB: the scale only.</p>
     */
    @Override
    public Mono<Void> start(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdopted(dataWarehouse)) {
            return scaleAdopted(tenant, dataWarehouse, true);
        }
        return abandonFailedUpgrade(tenant, dataWarehouse)
                .then(Mono.defer(() -> refreshPodTemplate(tenant, dataWarehouse)))
                .then(Mono.defer(() -> scale(tenant, dataWarehouse, 1)));
    }

    /**
     * A {@code start} does not go through on an upgrade in progress (409); on a FAILED upgrade it undoes it: the old database
     * starts again.
     */
    private Mono<Void> abandonFailedUpgrade(Tenant tenant, DataWarehouse dataWarehouse) {
        return existingTarget(tenant, dataWarehouse)
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    ManagedPostgresUpgrade.abandonIfFailed(client, NamespaceUtils.targetNamespace(target), dataWarehouse.getId(), labels(tenant, dataWarehouse));
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    /**
     * {@inheritDoc}
     *
     * <p>Adopted cluster (promoted): the operator upgrades the major version ({@code spec.postgresql.version},
     * {@code spec.dockerImage}).
     * Managed database: one step of {@link ManagedPostgresUpgrade#advance}, the target being the major version of
     * {@code managed.images.postgresql}.</p>
     */
    @Override
    public Mono<String> upgrade(Tenant tenant, DataWarehouse dataWarehouse, boolean resume) {
        if (isAdopted(dataWarehouse)) {
            return existingTarget(tenant, dataWarehouse)
                    .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                    .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                        ZalandoAdoptedCluster.upgrade(client, NamespaceUtils.targetNamespace(target), resourceName(dataWarehouse.getId()),
                                this.zalandoDefaultVersion, this.spiloImage);
                        dataWarehouse.setVersion(this.zalandoDefaultVersion);
                        return UPGRADE_DELEGATED;
                    }).subscribeOn(Schedulers.boundedElastic()));
        }
        return Mono.defer(() -> {
            String toImage = image(POSTGRESQL);
            Integer targetMajor = ManagedPostgresUpgrade.majorOf(toImage);
            if (targetMajor == null) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(
                        "graal.datawarehouse.managed.images.postgresql must carry a major version tag (for example postgres:18)"));
            }
            return existingTarget(tenant, dataWarehouse)
                    .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                    .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                        String phase = ManagedPostgresUpgrade.advance(client, NamespaceUtils.targetNamespace(target), dataWarehouse.getId(),
                                labels(tenant, dataWarehouse), toImage, targetMajor, resume, this.upgradeDeadlineHours * 3600, 7L * 24 * 3600);
                        if (ManagedPostgresUpgrade.SWITCHED.equals(phase)) {
                            dataWarehouse.setVersion(Integer.toString(targetMajor));
                        }
                        return phase;
                    }).subscribeOn(Schedulers.boundedElastic()));
        });
    }

    /**
     * The re-rendered template KEEPS the images of the existing StatefulSet (same container name). The configured
     * image ({@code managed.images.*}) applies to a NEW database: a PostgreSQL volume of major N does not start
     * under an N+1 server ("database files are incompatible with server"), and nothing upgrades it by itself.
     * Changing the major version of an existing database is an explicit action (dump/restore or pg_upgrade),
     * never the side effect of a start, of an enableTls or of an enableMigrationAccount after a setting change.
     */
    static io.fabric8.kubernetes.api.model.PodTemplateSpec keepImages(StatefulSet existing, io.fabric8.kubernetes.api.model.PodTemplateSpec rendered) {
        var old = existing.getSpec() == null || existing.getSpec().getTemplate() == null ? null : existing.getSpec().getTemplate().getSpec();
        if (old == null || rendered.getSpec() == null) {
            return rendered;
        }
        keepImages(old.getContainers(), rendered.getSpec().getContainers());
        keepImages(old.getInitContainers(), rendered.getSpec().getInitContainers());
        return rendered;
    }

    private static void keepImages(List<io.fabric8.kubernetes.api.model.Container> existing, List<io.fabric8.kubernetes.api.model.Container> rendered) {
        if (existing == null || rendered == null) {
            return;
        }
        for (var container : rendered) {
            existing.stream().filter(c -> c.getName().equals(container.getName()) && c.getImage() != null && !c.getImage().isBlank())
                    .findFirst().ifPresent(c -> {
                        container.setImage(c.getImage());
                        keepPgdata(c, container);
                    });
        }
    }

    /**
     * {@code PGDATA} follows the image: a database upgraded to a new major (ADR 0100, addendum) lives in {@code
     * pgdata<N>}, and a pod re-rendered on {@code pgdata} would make it start on the old directory, under a
     * server that is too new.
     */
    private static void keepPgdata(io.fabric8.kubernetes.api.model.Container existing, io.fabric8.kubernetes.api.model.Container rendered) {
        if (existing.getEnv() == null || rendered.getEnv() == null) {
            return;
        }
        existing.getEnv().stream().filter(e -> "PGDATA".equals(e.getName()) && e.getValue() != null).findFirst()
                .ifPresent(e -> rendered.getEnv().stream().filter(r -> "PGDATA".equals(r.getName())).forEach(r -> r.setValue(e.getValue())));
    }

    /** Whether a StatefulSet of a managed PostgreSQL still renders a pod without the platform's {@code pg_hba.conf}. */
    static boolean hbaOutdated(StatefulSet statefulSet) {
        var template = statefulSet.getSpec() == null ? null : statefulSet.getSpec().getTemplate();
        Map<String, String> annotations = template == null || template.getMetadata() == null ? null : template.getMetadata().getAnnotations();
        return annotations == null || !pgHbaConf().equals(annotations.get(PG_HBA_ANNOTATION));
    }

    private Mono<Void> refreshPodTemplate(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!POSTGRESQL.equals(engineOf(dataWarehouse))) {
            return Mono.empty();
        }
        String instanceType = ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).getInstanceType();
        return Mono.zip(existingTarget(tenant, dataWarehouse)
                                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client ->
                        refreshPodTemplate(client, NamespaceUtils.targetNamespace(t2.getT1()), tenant, dataWarehouse, t2.getT2().get(instanceType)))
                        .subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    /** {@code true} when the pod template was re-rendered; no StatefulSet: {@code false} (the scale then says DATAWAREHOUSE_NOT_FOUND). */
    boolean refreshPodTemplate(KubernetesClient client, String namespace, Tenant tenant, DataWarehouse dataWarehouse, InstanceType type) {
        String name = resourceName(dataWarehouse.getId());
        StatefulSet existing = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (existing == null || !hbaOutdated(existing)) {
            return false;
        }
        if (type == null) {
            // Refused rather than started on the volume's own (trusting) pg_hba.conf: the database stays as it is.
            String instanceType = ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).getInstanceType();
            log.warn("Managed warehouse {}: platform pg_hba.conf NOT set, instance type {} missing from the catalog — start refused",
                    dataWarehouse.getId(), instanceType);
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type", instanceType);
        }
        // What EXISTS only: a pod never cites a Secret that is not there (nor ours).
        boolean tls = ownCertificate(client.secrets().inNamespace(namespace).withName(tlsSecretName(dataWarehouse.getId())).get(), existing) != null;
        boolean migration = ownMigrationPassword(client.secrets().inNamespace(namespace).withName(migrationSecretName(dataWarehouse.getId())).get(), existing) != null;
        StatefulSet rendered = client.apps().statefulSets().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("datawarehouse.statefulset.yaml.ftl",
                        model(tenant, dataWarehouse, type, namespace, 1, tls, migration))).item();
        boolean[] replaced = {false};
        editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(name), statefulSet -> {
            // Re-checked on the object re-read by the PATCH (review of 2026-11-12): a concurrent enableTls or
            // enableMigrationAccount that already rendered the file wins, its TLS volume or accounts container is kept.
            replaced[0] = hbaOutdated(statefulSet);
            if (replaced[0]) {
                statefulSet.getSpec().setTemplate(keepImages(statefulSet, rendered.getSpec().getTemplate()));
            }
            return statefulSet;
        });
        if (replaced[0]) {
            log.info("Managed warehouse {}: platform pg_hba.conf set (local loop without trust), pod template re-rendered, the StatefulSet restarts its pod",
                    dataWarehouse.getId());
        }
        return replaced[0];
    }

    /**
     * TLS for a warehouse created before it (lot 1, no certificate): a new certificate, its Secret {@code <svc>-tls}
     * (one left by an attempt whose row was not written is replaced), then the pod template of the StatefulSet
     * re-rendered with TLS, by PATCH ({@code edit}: get + patch, the verbs of the Role). The StatefulSet rolls its pod:
     * a short interruption, the volume and its data are untouched. Returns the PEM to keep in the row.
     */
    @Override
    public Mono<String> enableTls(Tenant tenant, DataWarehouse dataWarehouse) {
        String instanceType = ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).getInstanceType();
        return Mono.zip(existingTarget(tenant, dataWarehouse)
                                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    InstanceType type = t2.getT2().get(instanceType);
                    if (type == null) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type", instanceType));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                        StatefulSet existing = client.apps().statefulSets().inNamespace(namespace).withName(resourceName(dataWarehouse.getId())).get();
                        // The accounts container only if its Secret is ours (a database of before the migration account has none yet).
                        boolean migration = existing != null && ownMigrationPassword(
                                client.secrets().inNamespace(namespace).withName(migrationSecretName(dataWarehouse.getId())).get(), existing) != null;
                        return enableTls(client, namespace, model(tenant, dataWarehouse, type, namespace, 1, true, migration), tenant, dataWarehouse);
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    String enableTls(KubernetesClient client, String namespace, Map<String, Object> root, Tenant tenant, DataWarehouse dataWarehouse) {
        String name = resourceName(dataWarehouse.getId());
        StatefulSet existing = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (existing == null) {
            throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId());
        }
        String tls = tlsSecretName(dataWarehouse.getId());
        // Review of #466: two concurrent starts must end with ONE key pair, the one of the Secret, which is also the
        // certificate the row keeps. So the Secret is never replaced while it is ours (owned by this StatefulSet): the
        // first creation wins (409 for the other, which then reads it), and a Secret left by an attempt whose row was
        // not written is reused. Only a Secret that is NOT ours (another owner, unreadable) is replaced.
        // 2026-11-12: ONE read, and the foreign one is only deleted at ITS version. Before, a second read saw the
        // Secret that a concurrent start had just created (OURS) and deleted it as foreign: both starts
        // kept each their own key (intermittent red of concurrentStartsAgreeOnOneMigrationPassword, same pattern).
        Secret currentTls = client.secrets().inNamespace(namespace).withName(tls).get();
        String pem = ownCertificate(currentTls, existing);
        if (pem == null && currentTls != null) {
            pem = replaceForeignSecret(client, namespace, tls, currentTls, after -> ownCertificate(after, existing));
        }
        if (pem == null) {
            SelfSignedCertificate certificate = certificate(dataWarehouse.getId(), namespace);
            try {
                client.secrets().inNamespace(namespace).resource(tlsSecret(namespace, tenant, dataWarehouse, ownerOf(existing), certificate)).create();
                pem = certificate.certificatePem();
            } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
                if (e.getCode() != 409) {
                    throw e;
                }
                // A concurrent start created it first: its certificate is the one.
                pem = ownCertificate(client.secrets().inNamespace(namespace).withName(tls).get(), existing);
                if (pem == null) {
                    throw e;
                }
            }
        }
        StatefulSet rendered = client.apps().statefulSets().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("datawarehouse.statefulset.yaml.ftl", root)).item();
        editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(name), statefulSet -> {
            statefulSet.getSpec().setTemplate(keepImages(statefulSet, rendered.getSpec().getTemplate()));
            return statefulSet;
        });
        log.info("Managed warehouse {}: TLS set (Secret {}, pod template updated, the StatefulSet restarts its pod)", dataWarehouse.getId(), tls);
        return pem;
    }

    @Override
    public Mono<String> enableMigrationAccount(Tenant tenant, DataWarehouse dataWarehouse, String candidatePassword) {
        if (candidatePassword == null || candidatePassword.isBlank()) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("migration_password"));
        }
        String instanceType = ((ExternalDataWarehouseOptions) dataWarehouse.getOptions()).getInstanceType();
        return Mono.zip(existingTarget(tenant, dataWarehouse)
                                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId()))),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    InstanceType type = t2.getT2().get(instanceType);
                    if (type == null) {
                        return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("instance_type", "a known instance type", instanceType));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                        return enableMigrationAccount(client, namespace, tenant, dataWarehouse, type, candidatePassword);
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    /**
     * Like {@link #enableTls}: the migration Secret is never replaced while it is OURS (owned by this StatefulSet) — the
     * first creation wins, a concurrent one (409) reads it — so the vault and the Secret agree on one password; a Secret
     * that is not ours (another owner, incomplete) is replaced. Then the pod template is re-rendered with the
     * {@code accounts} container (and TLS only if its Secret is ours): the StatefulSet rolls its pod once.
     */
    String enableMigrationAccount(KubernetesClient client, String namespace, Tenant tenant, DataWarehouse dataWarehouse, InstanceType type,
                                  String candidatePassword) {
        String name = resourceName(dataWarehouse.getId());
        StatefulSet existing = client.apps().statefulSets().inNamespace(namespace).withName(name).get();
        if (existing == null) {
            throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId());
        }
        String secretName = migrationSecretName(dataWarehouse.getId());
        Secret currentMigrate = client.secrets().inNamespace(namespace).withName(secretName).get();
        String password = ownMigrationPassword(currentMigrate, existing);
        if (password == null && currentMigrate != null) {
            password = replaceForeignSecret(client, namespace, secretName, currentMigrate, after -> ownMigrationPassword(after, existing));
        }
        if (password == null) {
            try {
                client.secrets().inNamespace(namespace).resource(migrationSecret(namespace, tenant, dataWarehouse, ownerOf(existing), candidatePassword)).create();
                password = candidatePassword;
            } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
                if (e.getCode() != 409) {
                    throw e;
                }
                // A concurrent start created it first: its password is the one.
                password = ownMigrationPassword(client.secrets().inNamespace(namespace).withName(secretName).get(), existing);
                if (password == null) {
                    throw e;
                }
            }
        }
        boolean tls = ownCertificate(client.secrets().inNamespace(namespace).withName(tlsSecretName(dataWarehouse.getId())).get(), existing) != null;
        StatefulSet rendered = client.apps().statefulSets().inNamespace(namespace)
                .load(this.freemarkerRenderer.renderFromTemplate("datawarehouse.statefulset.yaml.ftl",
                        model(tenant, dataWarehouse, type, namespace, 1, tls, true))).item();
        editWithRetry(client.apps().statefulSets().inNamespace(namespace).withName(name), statefulSet -> {
            statefulSet.getSpec().setTemplate(keepImages(statefulSet, rendered.getSpec().getTemplate()));
            return statefulSet;
        });
        log.info("Managed warehouse {}: migration account set (Secret {}, accounts container, the StatefulSet restarts its pod if its template changes)",
                dataWarehouse.getId(), secretName);
        return password;
    }

    /** The migration password of the Secret if it is OURS (owned by this StatefulSet, alphanumeric {@code password}), else {@code null}. */
    static String ownMigrationPassword(Secret secret, StatefulSet owner) {
        if (secret == null || secret.getData() == null || owner.getMetadata() == null || owner.getMetadata().getUid() == null) {
            return null;
        }
        boolean owned = secret.getMetadata() != null && secret.getMetadata().getOwnerReferences() != null
                && secret.getMetadata().getOwnerReferences().stream().anyMatch(r -> owner.getMetadata().getUid().equals(r.getUid()));
        String encoded = secret.getData().get("password");
        if (!owned || StringUtils.isBlank(encoded)) {
            return null;
        }
        try {
            String password = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
            // Only what graal-api draws (alphanumeric): anything else would land inside the SQL quotes of the script.
            return password.matches("[A-Za-z0-9]{20,128}") ? password : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Attempts of an optimistic-lock PATCH of a StatefulSet before the 409 is surfaced. */
    static final int EDIT_ATTEMPTS = 6;

    /**
     * {@code edit} (get + PATCH) retried on 409 "the object has been modified": the StatefulSet controller writes the
     * status of the same object, and two concurrent starts/stops of a warehouse patch it too. Each attempt re-reads
     * the object, so the change is applied on the fresh version. Other errors are not retried.
     */
    static StatefulSet editWithRetry(io.fabric8.kubernetes.client.dsl.Resource<StatefulSet> resource,
                                     java.util.function.UnaryOperator<StatefulSet> change) {
        for (int attempt = 1; ; attempt++) {
            try {
                return resource.edit(change::apply);
            } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
                if (e.getCode() != 409 || attempt >= EDIT_ATTEMPTS) {
                    throw e;
                }
                log.debug("StatefulSet modified between the read and the PATCH (409), attempt {}/{}", attempt, EDIT_ATTEMPTS);
                try {
                    Thread.sleep(20L * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /**
     * The certificate (PEM) of the TLS Secret if it is OURS — owned by this StatefulSet (same uid) and carrying a PEM
     * certificate and a key — else {@code null} (absent, foreign, or incomplete: to be replaced).
     */
    static String ownCertificate(Secret secret, StatefulSet owner) {
        if (secret == null || secret.getData() == null || owner.getMetadata() == null) {
            return null;
        }
        boolean owned = secret.getMetadata() != null && secret.getMetadata().getOwnerReferences() != null
                && secret.getMetadata().getOwnerReferences().stream().anyMatch(r -> owner.getMetadata().getUid() != null
                && owner.getMetadata().getUid().equals(r.getUid()));
        String crt = secret.getData().get("tls.crt");
        if (!owned || crt == null || StringUtils.isBlank(secret.getData().get("tls.key"))) {
            return null;
        }
        try {
            String pem = new String(Base64.getDecoder().decode(crt), StandardCharsets.US_ASCII);
            return pem.startsWith("-----BEGIN CERTIFICATE-----") ? pem : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A deleted Secret may linger a moment (finalizers): its re-creation would then answer 409. */
    /**
     * Removes a FOREIGN Secret read once ({@code foreign}), at ITS version only: if it has changed in the
     * meantime (a concurrent start replaced it with ours), the deletion is refused (409) and nothing is touched.
     * Returns the value of the Secret which is then ours ({@code ours}), otherwise {@code null} once the foreign
     * one is gone.
     */
    static String replaceForeignSecret(KubernetesClient client, String namespace, String name, Secret foreign,
                                       java.util.function.Function<Secret, String> ours) {
        try {
            client.secrets().inNamespace(namespace).withName(name).lockResourceVersion(foreign.getMetadata().getResourceVersion()).delete();
        } catch (io.fabric8.kubernetes.client.KubernetesClientException e) {
            if (e.getCode() != 409) {
                throw e;
            }
        }
        Secret after = client.secrets().inNamespace(namespace).withName(name).get();
        String theirs = ours.apply(after);
        if (theirs != null) {
            return theirs;
        }
        if (after != null) {
            awaitSecretGone(client, namespace, name);
        }
        return null;
    }

    private static void awaitSecretGone(KubernetesClient client, String namespace, String name) {
        for (int i = 0; i < 20 && client.secrets().inNamespace(namespace).withName(name).get() != null; i++) {
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Stopping = 0 replicas: the volume is kept. */
    @Override
    public Mono<Void> stop(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdopted(dataWarehouse)) {
            return scaleAdopted(tenant, dataWarehouse, false);
        }
        return scale(tenant, dataWarehouse, 0);
    }

    @Override
    public Mono<Void> delete(Tenant tenant, DataWarehouse dataWarehouse, boolean purge) {
        if (isAdopted(dataWarehouse)) {
            // ADR 0119: only OUR objects (CR, policy, secrets, volumes if purge); the source is never touched.
            return reachableTargetOrNothing(tenant, dataWarehouse, "suppression")
                    .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                        ZalandoAdoptedCluster.remove(client, NamespaceUtils.targetNamespace(target), resourceName(dataWarehouse.getId()), purge);
                        return Boolean.TRUE;
                    }).subscribeOn(Schedulers.boundedElastic()))
                    .then();
        }
        return reachableTargetOrNothing(tenant, dataWarehouse, "suppression")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    removeObjects(client, NamespaceUtils.targetNamespace(target), dataWarehouse.getId(), labels(tenant, dataWarehouse), purge);
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    /**
     * {@code running} (replica ready), {@code starting}, {@code stopped} (0 replicas wanted), {@code failed} (image
     * not found, restart loop, missing Secret), {@code unknown} (no StatefulSet).
     */
    @Override
    public Mono<String> findStatus(Tenant tenant, DataWarehouse dataWarehouse) {
        if (isAdopted(dataWarehouse)) {
            return reachableTargetOrNothing(tenant, dataWarehouse, "state")
                    .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> ZalandoAdoptedCluster.status(
                            ZalandoAdoptedCluster.find(client, NamespaceUtils.targetNamespace(target), resourceName(dataWarehouse.getId()))))
                            .subscribeOn(Schedulers.boundedElastic()))
                    .defaultIfEmpty("unknown");
        }
        return reachableTargetOrNothing(tenant, dataWarehouse, "state")
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    List<StatefulSet> sets = client.apps().statefulSets().inNamespace(namespace)
                            .withLabels(labels(tenant, dataWarehouse)).list().getItems();
                    if (sets.isEmpty()) {
                        return "unknown";
                    }
                    List<Pod> pods = client.pods().inNamespace(namespace).withLabels(labels(tenant, dataWarehouse)).list().getItems();
                    return status(sets.get(0), pods);
                }).subscribeOn(Schedulers.boundedElastic()))
                .defaultIfEmpty("unknown");
    }

    // --- Adopted Zalando cluster (ADR 0119) -------------------------------------------------------

    private static boolean isAdopted(DataWarehouse dataWarehouse) {
        return dataWarehouse.getOptions() instanceof PostgreSQLOptions options && options.isAdopted();
    }

    private Mono<Void> prepareAdopted(Tenant tenant, DataWarehouse dataWarehouse) {
        PostgreSQLOptions options = (PostgreSQLOptions) dataWarehouse.getOptions();
        String refused = ZalandoAdoptedCluster.refusal(options.getAdopt(), this.runNetworkPolicies.platformNamespace(),
                this.namespaceUtils.getRunNamespace(tenant));
        if (refused != null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(refused));
        }
        String size = StringUtils.trimToNull(options.getStorageSize());
        if (size == null || !STORAGE_SIZE.matcher(size).matches()
                || Quantity.parse(size).getNumericalAmount().compareTo(Quantity.parse(this.maxStorage).getNumericalAmount()) > 0) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("storage_size is required and bounded by " + this.maxStorage));
        }
        String storageClass = StringUtils.trimToNull(options.getStorageClass());
        if (storageClass == null) {
            // Ceph RBD only: never the node's local storage.
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("storage_class"));
        }
        if (!STORAGE_CLASS.matcher(storageClass).matches()) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("storage_class", "a storage class name", storageClass));
        }
        String instanceType = StringUtils.trimToNull(options.getInstanceType());
        if (instanceType == null) {
            return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
        }
        if (!this.runNetworkPolicies.isEnabled()) {
            return Mono.error(new FeatureDisabledException("datawarehouse.managed-network-policy"));
        }
        return deployableTarget(tenant, dataWarehouse)
                .flatMap(target -> this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId)
                        .flatMap(types -> types.containsKey(instanceType)
                                ? Mono.just(target)
                                : Mono.<KubernetesTarget>error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "instance_type", "a known instance type", instanceType))))
                .map(target -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    options.setHost(host(resourceName(dataWarehouse.getId()), namespace));
                    options.setPort(portOf(POSTGRESQL));
                    options.setDatabase(StringUtils.defaultIfBlank(StringUtils.trimToNull(options.getDatabase()), "analytics"));
                    options.setInstanceType(instanceType);
                    options.setStorageSize(size);
                    options.setStorageClass(storageClass);
                    dataWarehouse.setVersion(ZalandoAdoptedCluster.versionOf(options.getAdopt(), this.zalandoDefaultVersion));
                    return target;
                })
                .then();
    }

    @Override
    public Mono<DataWarehouse> adopt(Tenant tenant, DataWarehouse dataWarehouse, Map<String, String> credentials) {
        if (!isAdopted(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("not an adopted cluster"));
        }
        for (String key : List.of(ZalandoAdoptedCluster.S3_ACCESS_KEY, ZalandoAdoptedCluster.S3_SECRET_KEY,
                ZalandoAdoptedCluster.POSTGRES_PASSWORD, ZalandoAdoptedCluster.STANDBY_PASSWORD)) {
            if (credentials == null || StringUtils.isBlank(credentials.get(key))) {
                return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt credentials secret misses " + key));
            }
        }
        PostgreSQLOptions options = (PostgreSQLOptions) dataWarehouse.getOptions();
        return Mono.zip(deployableTarget(tenant, dataWarehouse),
                        this.instanceTypeManagerInputPort.findInstanceTypes(tenant).collectMap(InstanceType::getId))
                .flatMap(t2 -> {
                    InstanceType type = t2.getT2().get(options.getInstanceType());
                    if (type == null) {
                        return Mono.<DataWarehouse>error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(
                                "instance_type", "a known instance type", options.getInstanceType()));
                    }
                    return this.kubernetesClientFactory.usingKubeClient(t2.getT1(), client -> {
                        String namespace = NamespaceUtils.targetNamespace(t2.getT1());
                        String name = resourceName(dataWarehouse.getId());
                        Map<String, String> labels = labels(tenant, dataWarehouse);
                        if (ZalandoAdoptedCluster.find(client, namespace, name) != null) {
                            throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("cluster " + name + " already exists");
                        }
                        String backup = options.getAdopt().getBackupSecret();
                        String backupRefused = ZalandoAdoptedCluster.backupSecretRefusal(name, backup);
                        if (backupRefused != null) {
                            throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(backupRefused);
                        }
                        if (backup != null && !backup.isBlank() && client.secrets().inNamespace(namespace).withName(backup.trim()).get() == null) {
                            throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("adopt.backup_secret: Secret " + backup.trim()
                                    + " absent from " + namespace);
                        }
                        ZalandoAdoptedCluster.create(client, namespace, name,
                                ZalandoAdoptedCluster.clusterSpec(name, namespace, labels, options.getAdopt(), cpu(type), memoryMi(type),
                                        options.getStorageSize(), options.getStorageClass(), this.spiloImage, this.zalandoDefaultVersion),
                                ZalandoAdoptedCluster.secrets(name, namespace, labels, credentials),
                                ZalandoAdoptedCluster.networkPolicy(name, namespace, labels, tenant, this.runNetworkPolicies.platformNamespace(),
                                        this.runNetworkPolicies.platformApiLabels(), this.namespaceUtils.getRunNamespace(tenant), this.operatorNamespace,
                                        options.getAdopt().clientNamespacesOrEmpty()));
                        return dataWarehouse;
                    }).subscribeOn(Schedulers.boundedElastic());
                });
    }

    @Override
    public Mono<Void> updateAdoptedClients(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!isAdopted(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("not an adopted cluster"));
        }
        graal.systems.system.AdoptOptions adopt = ((PostgreSQLOptions) dataWarehouse.getOptions()).getAdopt();
        String refused = ZalandoAdoptedCluster.clientNamespacesRefusal(adopt == null ? null : adopt.getClientNamespaces(),
                this.runNetworkPolicies.platformNamespace(), this.namespaceUtils.getRunNamespace(tenant));
        if (refused != null) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(refused));
        }
        return existingTarget(tenant, dataWarehouse)
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    String name = resourceName(dataWarehouse.getId());
                    if (ZalandoAdoptedCluster.find(client, namespace, name) == null) {
                        throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId());
                    }
                    ZalandoAdoptedCluster.replaceNetworkPolicy(client, namespace,
                            ZalandoAdoptedCluster.networkPolicy(name, namespace, labels(tenant, dataWarehouse), tenant,
                                    this.runNetworkPolicies.platformNamespace(), this.runNetworkPolicies.platformApiLabels(),
                                    this.namespaceUtils.getRunNamespace(tenant), this.operatorNamespace, adopt.clientNamespacesOrEmpty()));
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    @Override
    public Mono<Void> updateAdoptedBackup(Tenant tenant, DataWarehouse dataWarehouse) {
        if (!isAdopted(dataWarehouse)) {
            return Mono.error(StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException("not an adopted cluster"));
        }
        graal.systems.system.AdoptOptions adopt = ((PostgreSQLOptions) dataWarehouse.getOptions()).getAdopt();
        String backup = adopt == null ? null : adopt.getBackupSecret();
        return existingTarget(tenant, dataWarehouse)
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    String namespace = NamespaceUtils.targetNamespace(target);
                    String name = resourceName(dataWarehouse.getId());
                    if (ZalandoAdoptedCluster.find(client, namespace, name) == null) {
                        throw StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId());
                    }
                    try {
                        ZalandoAdoptedCluster.setBackup(client, namespace, name, backup);
                    } catch (IllegalArgumentException | IllegalStateException e) {
                        throw StandardErrorCodes.DATAWAREHOUSE_INVALID.wrapAsException(e.getMessage());
                    }
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    @Override
    public Mono<Void> promote(Tenant tenant, DataWarehouse dataWarehouse) {
        return existingTarget(tenant, dataWarehouse)
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    ZalandoAdoptedCluster.promote(client, NamespaceUtils.targetNamespace(target), resourceName(dataWarehouse.getId()));
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    private Mono<Void> scaleAdopted(Tenant tenant, DataWarehouse dataWarehouse, boolean running) {
        return (running ? existingTarget(tenant, dataWarehouse) : targetInUse(tenant, dataWarehouse))
                .switchIfEmpty(Mono.error(StandardErrorCodes.DATAWAREHOUSE_NOT_FOUND.wrapAsException(dataWarehouse.getId())))
                .flatMap(target -> this.kubernetesClientFactory.usingKubeClient(target, client -> {
                    ZalandoAdoptedCluster.scale(client, NamespaceUtils.targetNamespace(target), resourceName(dataWarehouse.getId()), running);
                    return Boolean.TRUE;
                }).subscribeOn(Schedulers.boundedElastic()))
                .then();
    }

    static String status(StatefulSet statefulSet, List<Pod> pods) {
        String upgrading = ManagedPostgresUpgrade.statusOf(statefulSet);
        if (upgrading != null) {
            return upgrading;
        }
        int wanted = statefulSet.getSpec() == null || statefulSet.getSpec().getReplicas() == null ? 1 : statefulSet.getSpec().getReplicas();
        int ready = statefulSet.getStatus() == null || statefulSet.getStatus().getReadyReplicas() == null ? 0 : statefulSet.getStatus().getReadyReplicas();
        if (wanted == 0) {
            return "stopped";
        }
        for (Pod pod : pods) {
            if (pod.getStatus() == null) {
                continue;
            }
            List<ContainerStatus> statuses = new ArrayList<>();
            if (pod.getStatus().getInitContainerStatuses() != null) {
                statuses.addAll(pod.getStatus().getInitContainerStatuses());
            }
            if (pod.getStatus().getContainerStatuses() != null) {
                statuses.addAll(pod.getStatus().getContainerStatuses());
            }
            for (ContainerStatus status : statuses) {
                String reason = status.getState() != null && status.getState().getWaiting() != null ? status.getState().getWaiting().getReason() : null;
                if (reason != null && FAILED_REASONS.contains(reason)) {
                    return "failed";
                }
            }
        }
        return ready >= wanted ? "running" : "starting";
    }
}

package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.DatabaseKinds;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.OracleOptions;
import graal.systems.system.SqoopCommand;
import graal.systems.system.SqoopOptions;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.port.DataConnectionManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * "Turnkey" Sqoop (2026-10-19): the JDBC source of an {@code apachesqoop} job designated by a data CONNECTION
 * of the project ({@code connection_id}, ADR 0071) instead of a hand-written {@code --connect}.
 *
 * <h2>With a connection</h2>
 * <p>graal builds {@code --connect} (JDBC URL of the type, with the safe settings of {@code ExternalJdbc}: TLS
 * according to {@code ssl_mode}, MySQL through the image's MariaDB driver) and {@code --username}; the password
 * is the connection's secret, handed over under the rules of low-code secrets ({@link
 * LowCodeSecrets#boundSecret}: the job's IDENTITY has {@code /secret/read}, the secret carries {@code
 * graal.systems/project} = the project and {@code lowcode-host} = the connection's destination), through the
 * run's Secret ({@value #PASSWORD_ENV}, {@code secretKeyRef}) — never in the spec or in a ConfigMap — and read
 * by the facade ({@code --password-env}). The run's egress opens to the connection's destination only.</p>
 *
 * <h2>Without a connection</h2>
 * <p>The original syntax remains ({@code --connect jdbc:…} and {@code password_env}, job secret). If the
 * {@code --connect} targets a destination that a connection of the project DECLARES, the run's egress opens to
 * it (ADR
 * 0071 §4: a run only opens what the project declares); otherwise nothing changes (platform egress
 * only).</p>
 */
@Slf4j
@Component
public class SqoopConnections {

    /** The environment variable (and the key of the run's Secret) of the connection's password. */
    static final String PASSWORD_ENV = "GRAAL_SQOOP_PASSWORD";
    /** The templates' model ({@code sqoop.run.sh.ftl}): {@code url}, {@code username}, {@code passwordEnv}. */
    static final String MODEL = "sqoopConnection";

    private static final Pattern JDBC = Pattern.compile(
            "^jdbc:(postgresql|mysql|mariadb|sqlserver)://\\[?([A-Za-z0-9.:-]+?)]?(?::([0-9]{1,5}))?(?:[/;?].*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ORACLE = Pattern.compile(
            "^jdbc:oracle:thin:@(?:(?:tcps?:)?//)?([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?(?:[/:?].*)?$", Pattern.CASE_INSENSITIVE);

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final LowCodeSecrets secrets;

    public SqoopConnections(ObjectProvider<DataConnectionManagerInputPort> connections, LowCodeSecrets secrets) {
        this.connections = connections;
        this.secrets = secrets;
    }

    /**
     * @param url      the JDBC URL ({@code --connect}) when a connection provides it, otherwise {@code null}
     * @param username the connection's {@code --username}, may be empty
     * @param env      variable → plaintext password (run Secret only)
     * @param hosts    the destinations to open in the run's egress
     */
    public record Resolved(String url, String username, Map<String, String> env, Set<String> hosts) {
        @Override
        public String toString() {
            return "Resolved[url=" + this.url + ", env=" + this.env.keySet() + ", hosts=" + this.hosts + "]";
        }

        Map<String, Object> model() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("url", this.url);
            m.put("username", StringUtils.defaultString(this.username));
            m.put("passwordEnv", this.env.containsKey(PASSWORD_ENV) ? PASSWORD_ENV : "");
            return m;
        }
    }

    /** Empty for any other type, or for an original line whose destination is not declared. */
    /** ADR 0140: the database kinds of the add-on modules; none in the tests that build this class by hand. */
    private DatabaseKinds databaseKinds = DatabaseKinds.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDatabaseKinds(DatabaseKinds databaseKinds) {
        this.databaseKinds = databaseKinds;
    }

    public Mono<Optional<Resolved>> resolve(Tenant tenant, Job job, JobRun run) {
        if (!(job.getOptions() instanceof SqoopOptions sqoop)) {
            return Mono.just(Optional.empty());
        }
        boolean onDevice = run != null && StringUtils.isNotBlank(run.getDeviceId());
        DataConnectionManagerInputPort port = this.connections == null ? null : this.connections.getIfAvailable();
        String connectionId = StringUtils.trimToEmpty(sqoop.getConnectionId());
        if (connectionId.isEmpty()) {
            String destination = destination(connectOption(sqoop.getCommand()));
            if (destination == null || port == null || onDevice) {
                return Mono.just(Optional.empty());
            }
            return port.internalFindConnections(tenant, job.getProjectId())
                    .filter(c -> destination.equals(c.destination()))
                    .next()
                    .map(c -> Optional.of(new Resolved(null, null, Map.of(), Set.of(destination))))
                    .defaultIfEmpty(Optional.empty());
        }
        if (onDevice) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "connection_id: the connection of a Sqoop job is never handed to the cluster of a device"));
        }
        if (port == null) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "connection_id: the data connection service is not available"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .filter(c -> connectionId.equals(c.getId()))
                .next()
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "connection_id: " + connectionId + " is not a data connection of project " + job.getProjectId())))
                .flatMap(c -> {
                    String url;
                    try {
                        url = jdbcUrl(c, this.databaseKinds);
                    } catch (IllegalArgumentException e) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("connection_id: " + e.getMessage()));
                    }
                    String destination = c.destination();
                    Mono<Map<String, String>> env = StringUtils.isBlank(c.getSecretId()) ? Mono.just(Map.of())
                            : this.secrets.boundSecret(tenant, job, c.getSecretId(), destination).map(p -> Map.of(PASSWORD_ENV, p));
                    return env.map(e -> Optional.of(new Resolved(url, c.getUsername(), e, Set.of(destination))));
                });
    }

    /**
     * The JDBC URL of a relational connection, with the safe settings of {@code ExternalJdbc} as URL parameters
     * (Spark JDBC only takes the URL and user/password): timeouts, TLS according to {@code ssl_mode}, no LOCAL
     * INFILE.
     */
    static String jdbcUrl(DataConnection c) {
        return jdbcUrl(c, DatabaseKinds.NONE);
    }

    static String jdbcUrl(DataConnection c, DatabaseKinds kinds) {
        if (DataConnection.MODULE.equals(c.getType())) {
            // ADR 0140: the address of the kind carries its settings. The driver is the job's business.
            if (StringUtils.isBlank(c.getHost())) {
                throw new IllegalArgumentException("connection " + c.getId() + " has no host");
            }
            return kinds.jobAddress(c);
        }
        if (!c.relational()) {
            throw new IllegalArgumentException("connection " + c.getId() + " is of type " + c.getType()
                    + ", a database is expected (postgresql, mysql, mariadb, sqlserver, oracle)");
        }
        if (StringUtils.isBlank(c.getHost()) || StringUtils.isBlank(c.getDatabase())) {
            throw new IllegalArgumentException("connection " + c.getId() + " has no host or database");
        }
        String host = c.getHost().strip();
        String authority = (host.contains(":") ? "[" + host + "]" : host) + ":" + c.effectivePort();
        String database = c.getDatabase().strip();
        String ssl = StringUtils.trimToEmpty(c.getSslMode()).toLowerCase(Locale.ROOT);
        return switch (c.getType()) {
            case DataConnection.POSTGRESQL -> "jdbc:postgresql://" + authority + "/" + database
                    + "?connectTimeout=10&loginTimeout=30"
                    + (StringUtils.isBlank(c.getSchema()) ? "" : "&currentSchema=" + c.getSchema().strip())
                    + (ssl.isEmpty() ? "" : "&sslmode=" + switch (ssl) {
                        case "disable" -> "disable";
                        case "require" -> "require";
                        default -> "verify-full";
                    });
            case DataConnection.MYSQL, DataConnection.MARIADB -> "jdbc:mariadb://" + authority + "/" + database
                    + "?allowLocalInfile=false&allowMultiQueries=false&connectTimeout=10000"
                    + "&allowPublicKeyRetrieval=" + "disable".equals(ssl)
                    + (ssl.isEmpty() ? "" : "&sslMode=" + switch (ssl) {
                        case "disable" -> "disable";
                        case "require" -> "trust";
                        default -> "verify-full";
                    });
            case DataConnection.SQLSERVER -> "jdbc:sqlserver://" + authority + ";databaseName=" + database
                    + ";encrypt=" + !"disable".equals(ssl) + ";trustServerCertificate=" + "require".equals(ssl) + ";loginTimeout=30";
            case DataConnection.ORACLE -> OracleOptions.jobJdbcUrl(host, c.effectivePort(), database, ssl);
            default -> throw new IllegalArgumentException("type " + c.getType() + " not supported");
        };
    }

    /** The value of {@code --connect} (or {@code --connect=…}) of the Sqoop line, or {@code null}. */
    static String connectOption(String command) {
        if (StringUtils.isBlank(command)) {
            return null;
        }
        List<String> words;
        try {
            words = SqoopCommand.parse(command);
        } catch (IllegalArgumentException e) {
            return null;
        }
        for (int i = 1; i < words.size(); i++) {
            String w = words.get(i);
            if (w.startsWith("--connect=")) {
                return w.substring("--connect=".length());
            }
            if (w.equals("--connect") && i + 1 < words.size()) {
                return words.get(i + 1);
            }
        }
        return null;
    }

    /** {@code host:port} (lowercase, driver's default port) of a known JDBC URL, otherwise {@code null}. */
    static String destination(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = JDBC.matcher(url.strip());
        if (m.matches()) {
            String type = m.group(1).toLowerCase(Locale.ROOT);
            int port = m.group(3) != null ? Integer.parseInt(m.group(3)) : switch (type) {
                case "postgresql" -> 5432;
                case "sqlserver" -> 1433;
                default -> 3306;
            };
            return m.group(2).toLowerCase(Locale.ROOT) + ":" + port;
        }
        Matcher o = ORACLE.matcher(url.strip());
        if (o.matches()) {
            return o.group(1).toLowerCase(Locale.ROOT) + ":" + (o.group(2) != null ? Integer.parseInt(o.group(2)) : 1521);
        }
        return null;
    }
}

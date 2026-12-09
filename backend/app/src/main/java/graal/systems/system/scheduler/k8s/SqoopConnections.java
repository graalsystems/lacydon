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
import graal.systems.system.Job;
import graal.systems.system.JobRun;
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
 * Sqoop « clé en main » (2026-10-19) : la source JDBC d'un job {@code apachesqoop} désignée par une CONNEXION de
 * données du projet ({@code connection_id}, ADR 0071) au lieu d'un {@code --connect} écrit à la main.
 *
 * <h2>Avec une connexion</h2>
 * <p>graal construit {@code --connect} (URL JDBC du type, avec les réglages sûrs de {@code ExternalJdbc} : TLS selon
 * {@code ssl_mode}, MySQL par le pilote MariaDB de l'image) et {@code --username} ; le mot de passe est le secret de
 * la connexion, remis aux règles des secrets low-code ({@link LowCodeSecrets#boundSecret} : l'IDENTITÉ du job a
 * {@code /secret/read}, le secret porte {@code graal.systems/project} = le projet et {@code lowcode-host} = la
 * destination de la connexion), par le Secret du run ({@value #PASSWORD_ENV}, {@code secretKeyRef}) — jamais dans la
 * spec ni dans une ConfigMap — et lu par la façade ({@code --password-env}). L'egress du run s'ouvre vers la seule
 * destination de la connexion.</p>
 *
 * <h2>Sans connexion</h2>
 * <p>La syntaxe d'origine reste ({@code --connect jdbc:…} et {@code password_env}, secret du job). Si le
 * {@code --connect} vise une destination qu'une connexion du projet DÉCLARE, l'egress du run s'ouvre vers elle (ADR
 * 0071 §4 : un run n'ouvre que ce que le projet déclare) ; sinon rien ne change (egress de la plateforme seul).</p>
 */
@Slf4j
@Component
public class SqoopConnections {

    /** La variable d'environnement (et la clé du Secret du run) du mot de passe de la connexion. */
    static final String PASSWORD_ENV = "GRAAL_SQOOP_PASSWORD";
    /** Le modèle des gabarits ({@code sqoop.run.sh.ftl}) : {@code url}, {@code username}, {@code passwordEnv}. */
    static final String MODEL = "sqoopConnection";

    private static final Pattern JDBC = Pattern.compile(
            "^jdbc:(postgresql|mysql|mariadb|sqlserver)://\\[?([A-Za-z0-9.:-]+?)]?(?::([0-9]{1,5}))?(?:[/;?].*)?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ORACLE = Pattern.compile(
            "^jdbc:oracle:thin:@(?://)?([A-Za-z0-9.-]+)(?::([0-9]{1,5}))?(?:[/:].*)?$", Pattern.CASE_INSENSITIVE);

    private final ObjectProvider<DataConnectionManagerInputPort> connections;
    private final LowCodeSecrets secrets;

    public SqoopConnections(ObjectProvider<DataConnectionManagerInputPort> connections, LowCodeSecrets secrets) {
        this.connections = connections;
        this.secrets = secrets;
    }

    /**
     * @param url      l'URL JDBC ({@code --connect}) quand une connexion la fournit, sinon {@code null}
     * @param username {@code --username} de la connexion, peut être vide
     * @param env      variable → mot de passe en clair (Secret du run seulement)
     * @param hosts    les destinations à ouvrir dans l'egress du run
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

    /** Vide pour tout autre type, ou pour une ligne d'origine dont la destination n'est pas déclarée. */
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
                    "connection_id : la connexion d'un job Sqoop n'est jamais remise au cluster d'un device"));
        }
        if (port == null) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                    "connection_id : le service des connexions de données n'est pas disponible"));
        }
        return port.internalFindConnections(tenant, job.getProjectId())
                .filter(c -> connectionId.equals(c.getId()))
                .next()
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                        "connection_id : " + connectionId + " n'est pas une connexion de données du projet " + job.getProjectId())))
                .flatMap(c -> {
                    String url;
                    try {
                        url = jdbcUrl(c);
                    } catch (IllegalArgumentException e) {
                        return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException("connection_id : " + e.getMessage()));
                    }
                    String destination = c.destination();
                    Mono<Map<String, String>> env = StringUtils.isBlank(c.getSecretId()) ? Mono.just(Map.of())
                            : this.secrets.boundSecret(tenant, job, c.getSecretId(), destination).map(p -> Map.of(PASSWORD_ENV, p));
                    return env.map(e -> Optional.of(new Resolved(url, c.getUsername(), e, Set.of(destination))));
                });
    }

    /**
     * L'URL JDBC d'une connexion relationnelle, avec les réglages sûrs de {@code ExternalJdbc} en paramètres d'URL
     * (Spark JDBC ne prend que l'URL et user/password) : délais, TLS selon {@code ssl_mode}, pas de LOCAL INFILE.
     */
    static String jdbcUrl(DataConnection c) {
        if (!c.relational()) {
            throw new IllegalArgumentException("la connexion " + c.getId() + " est de type " + c.getType()
                    + ", une base est attendue (postgresql, mysql, mariadb, sqlserver, oracle)");
        }
        if (StringUtils.isBlank(c.getHost()) || StringUtils.isBlank(c.getDatabase())) {
            throw new IllegalArgumentException("la connexion " + c.getId() + " n'a pas d'hôte ou de base");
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
            case DataConnection.ORACLE -> "jdbc:oracle:thin:@//" + authority + "/" + database;
            default -> throw new IllegalArgumentException("type " + c.getType() + " non pris en charge");
        };
    }

    /** La valeur de {@code --connect} (ou {@code --connect=…}) de la ligne Sqoop, ou {@code null}. */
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

    /** {@code hôte:port} (minuscules, port par défaut du pilote) d'une URL JDBC connue, sinon {@code null}. */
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

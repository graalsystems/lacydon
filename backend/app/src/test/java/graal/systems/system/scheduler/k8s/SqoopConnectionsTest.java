package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.SqoopOptions;
import graal.systems.system.port.DataConnectionManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** {@link SqoopConnections} : la source JDBC d'un job Sqoop désignée par une connexion du projet (ADR 0071). */
class SqoopConnectionsTest {

    private static DataConnection connection(String type, String host, Integer port, String ssl) {
        DataConnection c = new DataConnection();
        c.setId("cnx-1");
        c.setType(type);
        c.setHost(host);
        c.setPort(port);
        c.setDatabase("energie");
        c.setUsername("lecteur");
        c.setSslMode(ssl);
        return c;
    }

    @Test
    @DisplayName("URL JDBC par type : pilotes de l'image spark-py (PostgreSQL, MariaDB pour MySQL, SQL Server, Oracle)")
    void jdbcUrls() {
        assertThat(SqoopConnections.jdbcUrl(connection("postgresql", "pg.example", null, "require")))
                .isEqualTo("jdbc:postgresql://pg.example:5432/energie?connectTimeout=10&loginTimeout=30&sslmode=require");
        assertThat(SqoopConnections.jdbcUrl(connection("mysql", "my.example", null, null)))
                .isEqualTo("jdbc:mariadb://my.example:3306/energie?allowLocalInfile=false&allowMultiQueries=false&connectTimeout=10000&allowPublicKeyRetrieval=false");
        assertThat(SqoopConnections.jdbcUrl(connection("sqlserver", "ms.example", 14330, "require")))
                .isEqualTo("jdbc:sqlserver://ms.example:14330;databaseName=energie;encrypt=true;trustServerCertificate=true;loginTimeout=30");
        assertThat(SqoopConnections.jdbcUrl(connection("oracle", "ora.example", null, null)))
                .isEqualTo("jdbc:oracle:thin:@//ora.example:1521/energie");
        assertThatThrownBy(() -> SqoopConnections.jdbcUrl(connection("sftp", "h", null, null))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("destination d'un --connect d'origine : hôte:port, port par défaut du pilote")
    void destinations() {
        assertThat(SqoopConnections.destination("jdbc:postgresql://PG.example/db")).isEqualTo("pg.example:5432");
        assertThat(SqoopConnections.destination("jdbc:mysql://my.example:3307/db?x=1")).isEqualTo("my.example:3307");
        assertThat(SqoopConnections.destination("jdbc:sqlserver://ms.example;databaseName=x")).isEqualTo("ms.example:1433");
        assertThat(SqoopConnections.destination("jdbc:oracle:thin:@//ora.example:1522/svc")).isEqualTo("ora.example:1522");
        assertThat(SqoopConnections.destination("jdbc:h2:mem:x")).isNull();
        assertThat(SqoopConnections.connectOption("import --connect=jdbc:postgresql://h/d --table t")).isEqualTo("jdbc:postgresql://h/d");
    }

    @SuppressWarnings("unchecked")
    private static SqoopConnections connections(DataConnection c, LowCodeSecrets secrets) {
        DataConnectionManagerInputPort port = Mockito.mock(DataConnectionManagerInputPort.class);
        when(port.internalFindConnections(any(), eq("project-id"))).thenReturn(Flux.just(c));
        ObjectProvider<DataConnectionManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(port);
        return new SqoopConnections(provider, secrets);
    }

    private static Job job(String command, String connectionId) {
        SqoopOptions o = (SqoopOptions) TemplateModels.options("apachesqoop");
        o.setCommand(command);
        o.setConnectionId(connectionId);
        return TemplateModels.job(o);
    }

    @Test
    @DisplayName("connexion : URL, utilisateur, mot de passe par le secret LIÉ à la destination, egress vers elle")
    void resolvesAConnection() {
        DataConnection c = connection("postgresql", "pg.example", null, null);
        c.setSecretId("secret-pg");
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecret(any(), any(), eq("secret-pg"), eq("pg.example:5432"))).thenReturn(Mono.just("mot-de-passe"));
        Optional<SqoopConnections.Resolved> r = connections(c, secrets)
                .resolve(new Tenant(), job("import --table t --hive-import", "cnx-1"), TemplateModels.jobRun()).block(Duration.ofSeconds(5));

        assertThat(r).hasValueSatisfying(v -> {
            assertThat(v.url()).startsWith("jdbc:postgresql://pg.example:5432/energie");
            assertThat(v.username()).isEqualTo("lecteur");
            assertThat(v.env()).isEqualTo(Map.of(SqoopConnections.PASSWORD_ENV, "mot-de-passe"));
            assertThat(v.hosts()).isEqualTo(Set.of("pg.example:5432"));
            assertThat(v.toString()).doesNotContain("mot-de-passe");
        });
    }

    @Test
    @DisplayName("connexion inconnue du projet, non relationnelle, ou secret refusé : 400, rien n'est remis")
    void refusals() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        when(secrets.boundSecret(any(), any(), anyString(), anyString())).thenReturn(Mono.error(new IllegalStateException("LOWCODE_SECRET")));
        DataConnection pg = connection("postgresql", "pg.example", null, null);
        assertThatThrownBy(() -> connections(pg, secrets).resolve(new Tenant(), job("import --table t", "autre"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("autre");
        assertThatThrownBy(() -> connections(connection("sftp", "h", null, null), secrets)
                .resolve(new Tenant(), job("import --table t", "cnx-1"), TemplateModels.jobRun()).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("une base est attendue");
        pg.setSecretId("secret-x");
        assertThatThrownBy(() -> connections(pg, secrets).resolve(new Tenant(), job("import --table t", "cnx-1"), TemplateModels.jobRun()).block())
                .hasMessageContaining("LOWCODE_SECRET");
    }

    @Test
    @DisplayName("ligne d'origine : egress ouvert seulement si une connexion du projet DÉCLARE la destination")
    void legacyConnectOpensOnlyDeclaredDestinations() {
        LowCodeSecrets secrets = Mockito.mock(LowCodeSecrets.class);
        SqoopConnections declared = connections(connection("postgresql", "pg.example", null, null), secrets);
        assertThat(declared.resolve(new Tenant(), job("import --connect jdbc:postgresql://pg.example/energie --table t", null),
                TemplateModels.jobRun()).block()).hasValueSatisfying(v -> {
            assertThat(v.url()).isNull();
            assertThat(v.env()).isEmpty();
            assertThat(v.hosts()).containsExactly("pg.example:5432");
        });
        assertThat(declared.resolve(new Tenant(), job("import --connect jdbc:postgresql://ailleurs.example/x --table t", null),
                TemplateModels.jobRun()).block()).isEmpty();
        Mockito.verifyNoInteractions(secrets);
    }
}

package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.DB2Options;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.ModuleOptions;
import graal.systems.system.PostgreSQLOptions;
import graal.systems.system.SqlServerOptions;
import graal.systems.system.SynapseOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The {@code ssl_mode} of a warehouse in the URL a {@code database-migration} run is given, for PostgreSQL, Synapse
 * and DB2 (MySQL, MariaDB and Oracle: {@link DatabaseMigrationMariaDbDriverTest}). Without a mode, the URL is the one
 * a migration had before modes were read: it must not stop working because nobody chose one.
 */
class DatabaseMigrationTlsUrlTest {

    private static final String POSTGRESQL = "jdbc:postgresql://dw.example:5432/db?currentSchema=app";
    private static final String SYNAPSE = "jdbc:sqlserver://dw.example:1433;database=db;encrypt=true;";
    private static final String DB2 = "jdbc:db2://dw.example:50000/db";
    /** A PEM of real shape (`+`, `/`, `=`), never read as a certificate here. */
    private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIB+ab/cd==\nQUJD\n-----END CERTIFICATE-----";

    private static String url(ExternalDataWarehouseOptions options, int port, String mode, String type) {
        options.setHost("dw.example");
        options.setPort(port);
        options.setDatabase("db");
        options.setSslMode(mode);
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setType(type);
        dw.setOptions(options);
        return JdbcUtils.getUrl(dw, TemplateModels.tenant(), null);
    }

    private static String postgresql(String mode) {
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setSchema("app");
        return url(o, 5432, mode, "external");
    }

    @Test
    @DisplayName("no ssl_mode: the URL of before, to the byte")
    void absentModeChangesNothing() {
        for (String mode : new String[]{null, "", " "}) {
            assertThat(postgresql(mode)).isEqualTo(POSTGRESQL);
            assertThat(url(new SynapseOptions(), 1433, mode, "external"))
                    .isEqualTo(SYNAPSE + "trustServerCertificate=true;loginTimeout=30;");
            assertThat(url(new DB2Options(), 50000, mode, "external")).isEqualTo(DB2);
        }
    }

    @Test
    @DisplayName("PostgreSQL: disable, require, verify-full on the JVM's trust store, as pgjdbc reads them")
    void postgresqlModes() {
        assertThat(postgresql("disable")).isEqualTo(POSTGRESQL + "&sslmode=disable");
        assertThat(postgresql("require")).isEqualTo(POSTGRESQL + "&sslmode=require");
        Properties read = org.postgresql.Driver.parseURL(postgresql("VERIFY"), null);
        assertThat(read.getProperty("sslmode")).isEqualTo("verify-full");
        assertThat(read.getProperty("sslfactory")).isEqualTo("org.postgresql.ssl.DefaultJavaSSLFactory");
    }

    @Test
    @DisplayName("managed PostgreSQL with its certificate: pinned inline, pgjdbc reads the PEM back as is")
    void managedPostgresqlIsPinned() {
        PostgreSQLOptions o = new PostgreSQLOptions();
        o.setSchema("app");
        o.setTlsCertificate(PEM + "\n");
        Properties read = org.postgresql.Driver.parseURL(url(o, 5432, "disable", "managed"), null);
        assertThat(read.getProperty("sslmode")).isEqualTo("verify-full");
        assertThat(read.getProperty("sslfactory")).isEqualTo("org.postgresql.ssl.SingleCertValidatingFactory");
        assertThat(read.getProperty("sslfactoryarg")).isEqualTo(PEM);
        // The certificate of a database the platform did not deploy is not a pin, as in ExternalJdbc.
        assertThat(url(o, 5432, null, "external")).isEqualTo(POSTGRESQL);
    }

    @Test
    @DisplayName("Synapse: any ssl_mode is encrypted and checked, as ExternalJdbc does")
    void synapseModes() {
        for (String mode : new String[]{"disable", "require", "verify"}) {
            assertThat(url(new SynapseOptions(), 1433, mode, "external"))
                    .as(mode).isEqualTo(SYNAPSE + "trustServerCertificate=false;loginTimeout=30;");
        }
    }

    @Test
    @DisplayName("DB2: sslConnection, and the host name for verify")
    void db2Modes() {
        assertThat(url(new DB2Options(), 50000, "disable", "external")).isEqualTo(DB2 + ":sslConnection=false;");
        assertThat(url(new DB2Options(), 50000, "require", "external")).isEqualTo(DB2 + ":sslConnection=true;");
        assertThat(url(new DB2Options(), 50000, "verify", "external"))
                .isEqualTo(DB2 + ":sslConnection=true;sslClientHostnameValidation=BASIC;");
    }

    @Test
    @DisplayName("DB2: the driver of jdbc:db2://host:port/database is JCC's, as in graal-api")
    void db2Driver() {
        DataWarehouse dw = new DataWarehouse();
        dw.setOptions(new DB2Options());
        assertThat(JdbcUtils.getDriver(dw)).isEqualTo("com.ibm.db2.jcc.DB2Driver");
    }

    @Test
    @DisplayName("a kind declared by a module: the migration is refused under the name of the kind, not of a class")
    void declaredKindHasNoDriver() {
        ModuleOptions options = new ModuleOptions();
        options.setKind("acme-db");
        assertThatThrownBy(() -> url(options, 30015, "require", "external"))
                .hasMessageContaining("a database migration has no driver for a data warehouse of kind acme-db");
        DataWarehouse dw = new DataWarehouse();
        dw.setOptions(options);
        assertThatThrownBy(() -> JdbcUtils.getDriver(dw)).hasMessageContaining("of kind acme-db");
        // Nor for an engine of the platform that the image has no driver for.
        dw.setOptions(new SqlServerOptions());
        assertThatThrownBy(() -> JdbcUtils.getDriver(dw)).hasMessageContaining("of kind SqlServer");
    }

    @Test
    @DisplayName("an ssl_mode nobody knows: the run is not rendered, never a connection in clear")
    void unknownModeIsRefused() {
        assertThatThrownBy(() -> postgresql("prefer")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> url(new SynapseOptions(), 1433, "prefer", "external"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> url(new DB2Options(), 50000, "prefer", "external"))
                .isInstanceOf(IllegalStateException.class);
    }
}

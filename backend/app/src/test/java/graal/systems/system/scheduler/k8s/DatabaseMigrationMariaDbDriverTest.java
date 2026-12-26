package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.DataWarehouse;
import graal.systems.system.ExternalDataWarehouseOptions;
import graal.systems.system.MariaDBOptions;
import graal.systems.system.MySQLOptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The {@code database-migration} type to MySQL and MariaDB (2026-11-12): the driver of the
 * {@code graal-runtime/liquibase} image is MariaDB Connector/J (LGPL-2.1) — MySQL returned
 * {@code com.mysql.jdbc.Driver} and {@code jdbc:mysql://}, absent from the image: every MySQL migration failed
 * ("Cannot find database driver"). Managed database: {@code verify-full} pinned to the database's certificate,
 * inline in the URL. The {@code liquibase.properties} template escapes the PEM's line breaks, and {@code run.sh}
 * masks the password that the driver puts back into {@code DatabaseMetaData.getURL()} (Liquibase prints it).
 */
class DatabaseMigrationMariaDbDriverTest {

    /** A PEM of real shape (base64 with `+`, `/`, `=`), never read as a certificate here. */
    private static final String PEM = "-----BEGIN CERTIFICATE-----\r\nMIIBszCCAVmgAwIBAgIU+ab/cd==\nQUJD\n-----END CERTIFICATE-----\n";
    private static final String PEM_NORMALISE = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIU+ab/cd==\nQUJD\n-----END CERTIFICATE-----\n";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private static DataWarehouse warehouse(ExternalDataWarehouseOptions options) {
        options.setHost("dw-x.ns.svc");
        options.setPort(3306);
        options.setDatabase("proof_db");
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setUsername("graal_migrate");
        dw.setOptions(options);
        return dw;
    }

    @Test
    @DisplayName("MySQL and MariaDB: MariaDB driver, jdbc:mariadb scheme (the driver refuses jdbc:mysql without permitMysqlScheme)")
    void mysqlGoesThroughTheMariaDbDriver() throws Exception {
        for (ExternalDataWarehouseOptions options : List.of(new MySQLOptions(), new MariaDBOptions())) {
            DataWarehouse dw = warehouse(options);
            assertThat(JdbcUtils.getDriver(dw)).isEqualTo("org.mariadb.jdbc.Driver");
            String url = JdbcUtils.getUrl(dw, TemplateModels.tenant(), null);
            assertThat(url).isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/proof_db");
            assertThat(new org.mariadb.jdbc.Driver().acceptsURL(url)).isTrue();
        }
        assertThat(new org.mariadb.jdbc.Driver().acceptsURL("jdbc:mysql://dw-x.ns.svc:3306/proof_db")).isFalse();
    }

    @Test
    @DisplayName("managed database: verify-full and the pinned certificate INLINE, which the driver reads back as is")
    void aManagedDatabaseIsPinned() throws Exception {
        MySQLOptions options = new MySQLOptions();
        options.setTlsCertificate(PEM);
        options.setSslMode("disable"); // ignored: the database's certificate takes precedence, as in ExternalJdbc#pinned
        String url = JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null);
        assertThat(url).isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/proof_db?sslMode=verify-full&serverSslCert=" + PEM_NORMALISE);
        org.mariadb.jdbc.Configuration conf = org.mariadb.jdbc.Configuration.parse(url);
        assertThat(conf.sslMode()).isEqualTo(org.mariadb.jdbc.export.SslMode.VERIFY_FULL);
        assertThat(conf.serverSslCert()).isEqualTo(PEM_NORMALISE);
        assertThat(conf.database()).isEqualTo("proof_db");
        assertThat(conf.allowPublicKeyRetrieval()).isFalse();
    }

    @Test
    @DisplayName("external database: its ssl_mode (disable → RSA key requested, require → trust, verify → verify-full), absent → default")
    void anExternalDatabaseFollowsItsSslMode() {
        Map<String, String> expected = new HashMap<>();
        expected.put("disable", "?sslMode=disable&allowPublicKeyRetrieval=true");
        expected.put("require", "?sslMode=trust");
        expected.put("VERIFY", "?sslMode=verify-full");
        expected.forEach((mode, suffix) -> {
            MariaDBOptions options = new MariaDBOptions();
            options.setSslMode(mode);
            assertThat(JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null))
                    .isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/proof_db" + suffix);
        });
        MariaDBOptions unknown = new MariaDBOptions();
        unknown.setSslMode("prefer");
        assertThatThrownBy(() -> JdbcUtils.getUrl(warehouse(unknown), TemplateModels.tenant(), null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("an Oracle migration follows its ssl_mode too (until ADR 0141 it connected in clear whatever it said)")
    void anOracleDatabaseFollowsItsSslMode() {
        Map<String, String> expected = new HashMap<>();
        expected.put(null, "@//dw-x.ns.svc:3306/proof_db");
        expected.put("require", "@tcps://dw-x.ns.svc:3306/proof_db?ssl_server_dn_match=false");
        expected.put("verify", "@tcps://dw-x.ns.svc:3306/proof_db?ssl_server_dn_match=true");
        expected.forEach((mode, suffix) -> {
            graal.systems.system.OracleOptions options = new graal.systems.system.OracleOptions();
            options.setSslMode(mode);
            assertThat(JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null))
                    .isEqualTo("jdbc:oracle:thin:" + suffix);
        });
    }

    @Test
    @DisplayName("a 'certificate' that would add parameters to the driver is refused")
    void aCertificateCannotInjectParameters() {
        for (String pem : List.of("-----BEGIN CERTIFICATE-----\nQUJD\n-----END CERTIFICATE-----&allowLocalInfile=true",
                "not a pem")) {
            MySQLOptions options = new MySQLOptions();
            options.setTlsCertificate(pem);
            assertThatThrownBy(() -> JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("liquibase.properties: the multiline URL and a value ending with a newline come back intact, with no key added")
    void thePropertiesFileRoundTrips() throws Exception {
        MySQLOptions options = new MySQLOptions();
        options.setTlsCertificate(PEM);
        DataWarehouse dw = warehouse(options);
        dw.setUsername("app\nclasspath: /tmp/x.jar\\");
        String url = JdbcUtils.getUrl(dw, TemplateModels.tenant(), null);
        Map<String, Object> root = new HashMap<>();
        root.put("driver", JdbcUtils.getDriver(dw));
        root.put("url", url);
        root.put("dataWarehouse", dw);
        String rendered = this.renderer.renderFromTemplateAsString("database-migration.liquibase.properties.ftl", root);
        Properties properties = new Properties();
        properties.load(new StringReader(rendered));
        assertThat(properties.getProperty("url")).isEqualTo(url);
        assertThat(properties.getProperty("driver")).isEqualTo("org.mariadb.jdbc.Driver");
        assertThat(properties.getProperty("username")).isEqualTo("app\nclasspath: /tmp/x.jar\\");
        assertThat(properties.stringPropertyNames())
                .containsExactlyInAnyOrder("driver", "url", "username", "liquibase.showBanner", "logLevel", "strict");
    }

    @Test
    @DisplayName("run.sh: Liquibase's output goes through `mask`, which replaces the literal value of the password; table in uppercase")
    void theRunScriptMasksThePassword(@TempDir Path dir) throws Exception {
        Path bash = Path.of("/bin/bash");
        assumeTrue(Files.isExecutable(bash), "bash absent");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration")));
        String script = this.renderer.renderFromTemplateAsString("database-migration.run.sh.ftl", root);
        assertThat(script).contains("FROM DATABASECHANGELOG\"").doesNotContain("FROM databasechangelog");
        assertThat(script.lines().filter(l -> l.startsWith("liquibase ")))
                .hasSize(3)
                .allSatisfy(l -> assertThat(l).endsWith(" 2>&1 | mask"));
        Matcher m = Pattern.compile("(?ms)^mask\\(\\) \\{.*?; }$").matcher(script);
        assertThat(m.find()).as("mask function").isTrue();
        Path sh = dir.resolve("mask.sh");
        Files.writeString(sh, "set -o pipefail\n" + m.group() + "\n"
                + "printf '%s\\n' \"jdbc:mariadb://h/db?user=u&password=${LIQUIBASE_COMMAND_PASSWORD}&sslMode=VERIFY_FULL\" "
                + "\"twice ${LIQUIBASE_COMMAND_PASSWORD}${LIQUIBASE_COMMAND_PASSWORD}\" | mask\n"
                + "(exit 3) | mask\n");
        // `\`, `&`, `%`, `.` and `*`: nothing is read as a pattern or an escape sequence.
        String password = "p\\n&%.*[a]$x";
        ProcessBuilder pb = new ProcessBuilder(bash.toString(), sh.toString()).redirectErrorStream(true);
        pb.environment().put("LIQUIBASE_COMMAND_PASSWORD", password);
        Process p = pb.start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.exitValue()).as("pipefail keeps Liquibase's code").isEqualTo(3);
        assertThat(out).doesNotContain(password)
                .contains("user=u&password=***&sslMode=VERIFY_FULL")
                .contains("twice ******");
    }
}

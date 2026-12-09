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
 * Le type {@code database-migration} vers MySQL et MariaDB (2026-11-12) : le pilote de l'image
 * {@code graal-runtime/liquibase} est MariaDB Connector/J (LGPL-2.1) — MySQL rendait {@code com.mysql.jdbc.Driver} et
 * {@code jdbc:mysql://}, absents de l'image : toute migration MySQL échouait (« Cannot find database driver »). Base
 * gérée : {@code verify-full} épinglé sur le certificat de la base, en ligne dans l'URL. Le gabarit
 * {@code liquibase.properties} échappe les fins de ligne du PEM, et {@code run.sh} masque le mot de passe que le pilote
 * remet dans {@code DatabaseMetaData.getURL()} (Liquibase l'imprime).
 */
class DatabaseMigrationMariaDbDriverTest {

    /** Un PEM de forme réelle (base64 avec `+`, `/`, `=`), jamais lu comme certificat ici. */
    private static final String PEM = "-----BEGIN CERTIFICATE-----\r\nMIIBszCCAVmgAwIBAgIU+ab/cd==\nQUJD\n-----END CERTIFICATE-----\n";
    private static final String PEM_NORMALISE = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIU+ab/cd==\nQUJD\n-----END CERTIFICATE-----\n";

    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());

    private static DataWarehouse warehouse(ExternalDataWarehouseOptions options) {
        options.setHost("dw-x.ns.svc");
        options.setPort(3306);
        options.setDatabase("preuve_db");
        DataWarehouse dw = new DataWarehouse();
        dw.setId("dw-1");
        dw.setUsername("graal_migrate");
        dw.setOptions(options);
        return dw;
    }

    @Test
    @DisplayName("MySQL et MariaDB : pilote MariaDB, schéma jdbc:mariadb (le pilote refuse jdbc:mysql sans permitMysqlScheme)")
    void mysqlGoesThroughTheMariaDbDriver() throws Exception {
        for (ExternalDataWarehouseOptions options : List.of(new MySQLOptions(), new MariaDBOptions())) {
            DataWarehouse dw = warehouse(options);
            assertThat(JdbcUtils.getDriver(dw)).isEqualTo("org.mariadb.jdbc.Driver");
            String url = JdbcUtils.getUrl(dw, TemplateModels.tenant(), null);
            assertThat(url).isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/preuve_db");
            assertThat(new org.mariadb.jdbc.Driver().acceptsURL(url)).isTrue();
        }
        assertThat(new org.mariadb.jdbc.Driver().acceptsURL("jdbc:mysql://dw-x.ns.svc:3306/preuve_db")).isFalse();
    }

    @Test
    @DisplayName("base gérée : verify-full et le certificat épinglé EN LIGNE, que le pilote relit tel quel")
    void aManagedDatabaseIsPinned() throws Exception {
        MySQLOptions options = new MySQLOptions();
        options.setTlsCertificate(PEM);
        options.setSslMode("disable"); // ignoré : le certificat de la base l'emporte, comme dans ExternalJdbc#pinned
        String url = JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null);
        assertThat(url).isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/preuve_db?sslMode=verify-full&serverSslCert=" + PEM_NORMALISE);
        org.mariadb.jdbc.Configuration conf = org.mariadb.jdbc.Configuration.parse(url);
        assertThat(conf.sslMode()).isEqualTo(org.mariadb.jdbc.export.SslMode.VERIFY_FULL);
        assertThat(conf.serverSslCert()).isEqualTo(PEM_NORMALISE);
        assertThat(conf.database()).isEqualTo("preuve_db");
        assertThat(conf.allowPublicKeyRetrieval()).isFalse();
    }

    @Test
    @DisplayName("base externe : son ssl_mode (disable → clé RSA demandée, require → trust, verify → verify-full), absent → défaut")
    void anExternalDatabaseFollowsItsSslMode() {
        Map<String, String> expected = new HashMap<>();
        expected.put("disable", "?sslMode=disable&allowPublicKeyRetrieval=true");
        expected.put("require", "?sslMode=trust");
        expected.put("VERIFY", "?sslMode=verify-full");
        expected.forEach((mode, suffix) -> {
            MariaDBOptions options = new MariaDBOptions();
            options.setSslMode(mode);
            assertThat(JdbcUtils.getUrl(warehouse(options), TemplateModels.tenant(), null))
                    .isEqualTo("jdbc:mariadb://dw-x.ns.svc:3306/preuve_db" + suffix);
        });
        MariaDBOptions unknown = new MariaDBOptions();
        unknown.setSslMode("prefer");
        assertThatThrownBy(() -> JdbcUtils.getUrl(warehouse(unknown), TemplateModels.tenant(), null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("un « certificat » qui ajouterait des paramètres au pilote est refusé")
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
    @DisplayName("liquibase.properties : l'URL multiligne et une valeur à fin de ligne reviennent intactes, sans clé ajoutée")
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
    @DisplayName("run.sh : la sortie de Liquibase passe par `masque`, qui remplace la valeur littérale du mot de passe ; table en majuscules")
    void theRunScriptMasksThePassword(@TempDir Path dir) throws Exception {
        Path bash = Path.of("/bin/bash");
        assumeTrue(Files.isExecutable(bash), "bash absent");
        Map<String, Object> root = TemplateModels.prepared(TemplateModels.job(TemplateModels.options("database-migration")));
        String script = this.renderer.renderFromTemplateAsString("database-migration.run.sh.ftl", root);
        assertThat(script).contains("FROM DATABASECHANGELOG\"").doesNotContain("FROM databasechangelog");
        assertThat(script.lines().filter(l -> l.startsWith("liquibase ")))
                .hasSize(3)
                .allSatisfy(l -> assertThat(l).endsWith(" 2>&1 | masque"));
        Matcher m = Pattern.compile("(?ms)^masque\\(\\) \\{.*?; }$").matcher(script);
        assertThat(m.find()).as("fonction masque").isTrue();
        Path sh = dir.resolve("masque.sh");
        Files.writeString(sh, "set -o pipefail\n" + m.group() + "\n"
                + "printf '%s\\n' \"jdbc:mariadb://h/db?user=u&password=${LIQUIBASE_COMMAND_PASSWORD}&sslMode=VERIFY_FULL\" "
                + "\"deux fois ${LIQUIBASE_COMMAND_PASSWORD}${LIQUIBASE_COMMAND_PASSWORD}\" | masque\n"
                + "(exit 3) | masque\n");
        // `\`, `&`, `%`, `.` et `*` : rien n'est lu comme motif ni comme séquence d'échappement.
        String password = "p\\n&%.*[a]$x";
        ProcessBuilder pb = new ProcessBuilder(bash.toString(), sh.toString()).redirectErrorStream(true);
        pb.environment().put("LIQUIBASE_COMMAND_PASSWORD", password);
        Process p = pb.start();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.exitValue()).as("pipefail garde le code de Liquibase").isEqualTo(3);
        assertThat(out).doesNotContain(password)
                .contains("user=u&password=***&sslMode=VERIFY_FULL")
                .contains("deux fois ******");
    }
}

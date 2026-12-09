package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Lot 0, volet moteurs : TOUS les moteurs lisent le catalogue Iceberg {@code graal} par le nom des
 * tables, depuis UNE source — le bloc catalogue de l'init-container {@code pull-secrets-and-files}, qui
 * écrit {@code /workspace/secrets/iceberg.json} (adresse et authentification, seuls points propres au
 * serveur de catalogue) et ses traductions par moteur ({@code catalog/spark.conf}, recopié par le run Spark
 * dans un fichier de propriétés 0600 passé par {@code --properties-file},
 * {@code catalog/.pyiceberg.yaml}, {@code catalog/flink.sql}).
 *
 * <p>Les gabarits sont RENDUS par FreeMarker puis EXÉCUTÉS (sh et jq pour l'init-container, bash pour
 * les scripts de run), {@code /workspace} et {@code /tmp/graal-catalog} redirigés sous un répertoire
 * temporaire — avec un jeton de run, puis sans. Le golden fige le texte ; ce test prouve ce qu'il fait.
 * Sans {@code jq} ou {@code bash} sur la machine, les cas d'exécution sont sautés (pas rougis).</p>
 */
class CatalogTemplatesTest {

    private static final String RUN_TOKEN = "jeton'du.run";
    private final FreemarkerRenderer renderer = new FreemarkerRenderer(Optional.empty());
    private final JsonMapper json = JsonMapper.builder().build();

    @TempDir
    Path dir;

    // ── La source : l'init-container ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("avec un jeton de run : iceberg.json (propriétés REST) et les trois traductions, générées par jq")
    void withARunTokenTheInitContainerWritesTheSourceAndItsTranslations() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh"), "jq ou sh absent");
        Result result = runInit(RUN_TOKEN);
        assertThat(result.exit).as(result.output).isZero();

        JsonNode config = this.json.readTree(Files.readString(secrets("iceberg.json")));
        assertThat(config.get("catalog").asString()).isEqualTo("graal");
        assertThat(config.get("namespace").asString()).isEqualTo("t_energie_demo");
        // Les lecteurs d'avant (low-code, sqoop) relisent uri et token.
        assertThat(config.get("uri").asString()).isEqualTo("http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo");
        assertThat(config.get("token").asString()).isEqualTo(RUN_TOKEN);
        assertThat(this.json.convertValue(config.get("properties"), Map.class)).containsExactly(
                Map.entry("type", "rest"),
                Map.entry("uri", "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo"),
                Map.entry("token", RUN_TOKEN));

        assertThat(Files.readAllLines(secrets("catalog/spark.conf"))).containsExactly(
                "spark.sql.extensions=org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions",
                "spark.sql.catalog.graal=org.apache.iceberg.spark.SparkCatalog",
                "spark.sql.defaultCatalog=graal",
                "spark.sql.catalog.graal.io-impl=org.apache.iceberg.aws.s3.S3FileIO",
                "spark.sql.catalog.graal.default-namespace=t_energie_demo",
                "spark.sql.catalog.graal.type=rest",
                "spark.sql.catalog.graal.uri=http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo",
                "spark.sql.catalog.graal.token=" + RUN_TOKEN);

        assertThat(Files.readString(secrets("catalog/.pyiceberg.yaml"))).isEqualTo("""
                catalog:
                  graal:
                    type: "rest"
                    uri: "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo"
                    token: "jeton'du.run"
                default-catalog: "graal"
                """);

        // Une apostrophe dans une valeur est doublée : le littéral SQL ne se referme pas.
        assertThat(Files.readString(secrets("catalog/flink.sql")).strip()).isEqualTo(
                "CREATE CATALOG `graal` WITH ('type'='iceberg', 'io-impl'='org.apache.iceberg.aws.s3.S3FileIO', "
                        + "'default-database'='t_energie_demo', 'catalog-type'='rest', "
                        + "'uri'='http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo', 'token'='jeton''du.run');");

        // Le jeton n'est jamais affiché : seuls les fichiers 0600 le portent.
        assertThat(result.output).doesNotContain(RUN_TOKEN).contains("Catalogue Iceberg : http://graal-api");
    }

    @Test
    @DisplayName("sans jeton de run : ni iceberg.json, ni traductions, et le journal le dit")
    void withoutARunTokenNothingIsWritten() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh"), "jq ou sh absent");
        Result result = runInit("");
        assertThat(result.exit).as(result.output).isZero();
        assertThat(secrets("iceberg.json")).doesNotExist();
        assertThat(secrets("catalog")).doesNotExist();
        assertThat(result.output).contains("aucun jeton de run");
    }

    @Test
    @DisplayName("mode rest (ADR 0087) : les propriétés visent Polaris, le jeton de run devient la credential OAuth2 ; les lecteurs d'avant gardent la façade")
    void restModeWritesThePolarisProperties() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh"), "jq ou sh absent");
        tools.jackson.databind.node.ObjectNode r = this.json.createObjectNode().put("token", RUN_TOKEN);
        r.putObject("catalog").put("namespace", "t_energie_demo").put("mode", "rest")
                .put("uri", "http://graal-polaris.graal.svc:8181/api/catalog").put("warehouse", "graal").put("credential", RUN_TOKEN)
                .put("oauth2-server-uri", "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo/v1/oauth/tokens")
                .put("scope", "polaris").put("header.X-Iceberg-Access-Delegation", "vended-credentials");
        Result result = runInit(RUN_TOKEN, this.json.writeValueAsString(r));
        assertThat(result.exit).as(result.output).isZero();

        JsonNode config = this.json.readTree(Files.readString(secrets("iceberg.json")));
        assertThat(config.get("uri").asString()).isEqualTo("http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo");
        assertThat(config.get("token").asString()).isEqualTo(RUN_TOKEN);
        assertThat(this.json.convertValue(config.get("properties"), Map.class)).containsExactly(
                Map.entry("type", "rest"),
                Map.entry("uri", "http://graal-polaris.graal.svc:8181/api/catalog"),
                Map.entry("credential", RUN_TOKEN),
                Map.entry("oauth2-server-uri", "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo/v1/oauth/tokens"),
                Map.entry("scope", "polaris"),
                Map.entry("warehouse", "graal"),
                Map.entry("header.X-Iceberg-Access-Delegation", "vended-credentials"));
        assertThat(Files.readAllLines(secrets("catalog/spark.conf")))
                .contains("spark.sql.catalog.graal.uri=http://graal-polaris.graal.svc:8181/api/catalog",
                        "spark.sql.catalog.graal.credential=" + RUN_TOKEN, "spark.sql.catalog.graal.warehouse=graal",
                        "spark.sql.catalog.graal.header.X-Iceberg-Access-Delegation=vended-credentials")
                .noneMatch(l -> l.startsWith("spark.sql.catalog.graal.token="));
        assertThat(Files.readString(secrets("catalog/.pyiceberg.yaml"))).contains("    credential: \"jeton'du.run\"\n")
                .contains("    oauth2-server-uri: \"http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo/v1/oauth/tokens\"\n");
        assertThat(Files.readString(secrets("catalog/flink.sql"))).contains("'credential'='jeton''du.run'", "'warehouse'='graal'");
        assertThat(result.output).doesNotContain(RUN_TOKEN).contains("Catalogue Iceberg : http://graal-polaris.graal.svc:8181/api/catalog");
    }

    @Test
    @DisplayName("réponse du jeton de run illisible (bloc catalog malformé) : aucun fichier, et le journal le dit")
    void malformedResponseWritesNothing() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh"), "jq ou sh absent");
        Result result = runInit(RUN_TOKEN, this.json.writeValueAsString(this.json.createObjectNode().put("token", RUN_TOKEN).put("catalog", "pas-un-objet")));
        assertThat(result.exit).as(result.output).isZero();
        assertThat(secrets("iceberg.json")).doesNotExist();
        assertThat(secrets("catalog")).doesNotExist();
        assertThat(result.output).contains("réponse du jeton de run illisible").doesNotContain(RUN_TOKEN);
    }

    @Test
    @DisplayName("l'adresse et l'authentification du catalogue ne sont écrites qu'à UN endroit : l'init-container")
    void addressAndAuthenticationLiveOnlyInTheInitContainer() throws IOException {
        Path templates = Path.of("src/main/resources/templates");
        List<String> consumers = List.of("catalog.spark.sh.ftl", "catalog.python.sh.ftl", "flink.run.sh.ftl",
                "spark.run.sh.ftl", "hive.run.sh.ftl", "sqoop.run.sh.ftl", "graal_catalog.py");
        for (String consumer : consumers) {
            String source = Files.readString(templates.resolve(consumer));
            assertThat(source).as(consumer).doesNotContain("/iceberg/${").doesNotContain("run-token")
                    .doesNotContain("RUN_TOKEN");
        }
        String init = Files.readString(templates.resolve("pull-secrets-and-files.yaml.ftl"));
        // L'adresse et l'authentification viennent du bloc `catalog` que rend graal-api (ADR 0087) ; la façade
        // n'est que le repli d'une réponse sans bloc, et l'adresse des lecteurs d'avant.
        assertThat(init).contains("CATALOG_URI=$(printf '%s' \"$RUN_TOKEN_RES\" | jq -r --arg facade \"${apiUrl}/iceberg/${tenant.id}\" '.catalog.uri // $facade')")
                .contains("CATALOG_AUTH=$(printf '%s' \"$RUN_TOKEN_RES\" | jq -c '(.catalog // {}) as $c | if $c.mode == \"rest\" then");
        // Chaque moteur consomme la traduction qui lui revient.
        assertThat(Files.readString(templates.resolve("spark.run.sh.ftl"))).contains("<#include \"catalog.spark.sh.ftl\">")
                .contains("\"${r\"${CATALOG[@]}\"}\"");
        for (String python : List.of("python.run.sh.ftl", "notebook.run.sh.ftl", "local.prelude.sh.ftl")) {
            assertThat(Files.readString(templates.resolve(python))).as(python).contains("<#include \"catalog.python.sh.ftl\">");
        }
        assertThat(Files.readString(templates.resolve("flink.run.sh.ftl")))
                .contains("export GRAAL_FLINK_CATALOG_SQL=/workspace/secrets/catalog/flink.sql");
    }

    // ── Les consommateurs : Spark, Python ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("Spark : spark.conf devient un fichier de propriétés 0600 ; la ligne de commande ne porte que --properties-file, jamais le jeton")
    void sparkReadsItsTranslation() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh") && Files.isExecutable(Path.of("/bin/bash")), "jq, sh ou bash absent");
        runInit(RUN_TOKEN);
        Result result = runBash(this.renderer.renderFromTemplateAsString("catalog.spark.sh.ftl", Map.of()),
                "for a in \"${CATALOG[@]}\"; do printf 'ARG %s\\n' \"$a\"; done; printf 'NS %s\\n' \"$GRAAL_ICEBERG_NS\"");
        assertThat(result.exit).as(result.output).isZero();
        Path file = this.dir.resolve("tmp/graal-catalog/spark.properties");
        // Revue du 2026-10-20 (défaut 7) : /proc/<pid>/cmdline de spark-submit ne montre plus le jeton.
        assertThat(result.lines("ARG ")).containsExactly("--properties-file", file.toString());
        assertThat(result.output).doesNotContain(RUN_TOKEN);
        assertThat(Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE);
        // Lu comme spark-submit le lit (Utils.getPropertiesFromFile : Properties.load, UTF-8).
        Map<String, String> properties = sparkProperties(file);
        assertThat(properties).hasSize(8)
                .containsEntry("spark.sql.extensions", "org.apache.iceberg.spark.extensions.IcebergSparkSessionExtensions")
                .containsEntry("spark.sql.defaultCatalog", "graal")
                .containsEntry("spark.sql.catalog.graal.uri", "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo")
                .containsEntry("spark.sql.catalog.graal.token", RUN_TOKEN);
        assertThat(result.lines("NS ")).containsExactly("t_energie_demo");
    }

    @Test
    @DisplayName("Spark : une valeur portant \\ (échappement de Properties) arrive intacte dans la conf")
    void sparkPropertiesKeepBackslashes() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && onPath("sed"), "bash ou sed absent");
        Files.createDirectories(secrets("catalog"));
        String value = "a\\u0041\\n=b:c \\";
        Files.writeString(secrets("catalog/spark.conf"), "spark.sql.catalog.graal.default-namespace=t_x\n"
                + "spark.sql.catalog.graal.credential=" + value + "\n");
        Result result = runBash(this.renderer.renderFromTemplateAsString("catalog.spark.sh.ftl", Map.of()), "printf 'NS %s\\n' \"$GRAAL_ICEBERG_NS\"");
        assertThat(result.exit).as(result.output).isZero();
        assertThat(sparkProperties(this.dir.resolve("tmp/graal-catalog/spark.properties")))
                .containsEntry("spark.sql.catalog.graal.credential", value.strip());
        assertThat(result.lines("NS ")).containsExactly("t_x");
    }

    @Test
    @DisplayName("Spark sans jeton : fichier de propriétés vide ; hive et sqoop (icebergEphemeral) : catalogue éphémère")
    void sparkWithoutTokenHasNoCatalogUnlessEphemeral() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")), "bash absent");
        Path file = this.dir.resolve("tmp/graal-catalog/spark.properties");
        Result spark = runBash(this.renderer.renderFromTemplateAsString("catalog.spark.sh.ftl", Map.of()),
                "for a in \"${CATALOG[@]}\"; do printf 'ARG %s\\n' \"$a\"; done");
        assertThat(spark.lines("ARG ")).containsExactly("--properties-file", file.toString());
        assertThat(sparkProperties(file)).isEmpty();
        assertThat(spark.output).contains("catalogue Iceberg graal non configuré");

        Result hive = runBash(this.renderer.renderFromTemplateAsString("catalog.spark.sh.ftl", Map.of("icebergEphemeral", true)),
                "printf 'NS %s\\n' \"$GRAAL_ICEBERG_NS\"");
        assertThat(sparkProperties(file)).containsEntry("spark.sql.catalog.graal.type", "hadoop")
                .containsEntry("spark.sql.defaultCatalog", "graal");
        assertThat(hive.lines("NS ")).containsExactly("default");
    }

    /** Le fichier lu comme Spark le lit : {@code Properties.load} sur un lecteur UTF-8, valeurs rognées. */
    private static Map<String, String> sparkProperties(Path file) throws IOException {
        java.util.Properties properties = new java.util.Properties();
        try (java.io.Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        Map<String, String> out = new HashMap<>();
        properties.stringPropertyNames().forEach(k -> out.put(k, properties.getProperty(k).strip()));
        return out;
    }

    @Test
    @DisplayName("Python : PYICEBERG_HOME vers la traduction, module graal écrit tel quel et mis sur PYTHONPATH")
    void pythonReadsItsTranslationAndGetsTheModule() throws Exception {
        assumeTrue(onPath("jq") && onPath("sh") && Files.isExecutable(Path.of("/bin/bash")), "jq, sh ou bash absent");
        runInit(RUN_TOKEN);
        String script = this.renderer.renderFromTemplateAsString("catalog.python.sh.ftl", Map.of());
        Result result = runBash(script, "printf 'HOME %s\\n' \"$PYICEBERG_HOME\"; printf 'PATH %s\\n' \"$PYTHONPATH\"");
        assertThat(result.exit).as(result.output).isZero();
        assertThat(result.lines("HOME ")).containsExactly(this.dir.resolve("workspace/secrets/catalog").toString());
        assertThat(result.lines("PATH ").get(0)).startsWith(this.dir.resolve("tmp/graal-catalog/python").toString());
        String module = Files.readString(this.dir.resolve("tmp/graal-catalog/python/graal/__init__.py"));
        // Le module, octet pour octet (les chemins redirigés par ce test mis à part).
        assertThat(module).isEqualTo(redirect(Files.readString(Path.of("src/main/resources/templates/graal_catalog.py"))));
        assertThat(script).doesNotContain(RUN_TOKEN);
    }

    @Test
    @DisplayName("Python sans jeton : pas de PYICEBERG_HOME, le module est là et le dira à l'appel")
    void pythonWithoutTokenStillGetsTheModule() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && onPath("mkdir") && onPath("cat"), "bash absent");
        Result result = runBash(this.renderer.renderFromTemplateAsString("catalog.python.sh.ftl", Map.of()),
                "printf 'HOME [%s]\\n' \"${PYICEBERG_HOME:-}\"");
        assertThat(result.lines("HOME ")).containsExactly("[]");
        assertThat(this.dir.resolve("tmp/graal-catalog/python/graal/__init__.py")).exists();
    }

    // ── Plomberie ────────────────────────────────────────────────────────────────────────────────

    private Path secrets(String name) {
        return this.dir.resolve("workspace/secrets").resolve(name);
    }

    /** Le bloc catalogue de l'init-container rendu ({@code if [ -n "$RUN_TOKEN" ] … fi}), exécuté par sh. */
    private Result runInit(String runToken, String response) throws Exception {
        Map<String, Object> root = TemplateModels.run(TemplateModels.job(TemplateModels.options("python")));
        String rendered = this.renderer.renderFromTemplateAsString("pull-secrets-and-files.yaml.ftl", root);
        @SuppressWarnings("unchecked")
        Map<String, Object> container = ((List<Map<String, Object>>) new Yaml(new SafeConstructor(new LoaderOptions()))
                .load(rendered)).get(0);
        @SuppressWarnings("unchecked")
        String script = String.join("\n", (List<String>) container.get("args"));
        int start = script.indexOf("if [ -n \"$RUN_TOKEN\" ]; then");
        int end = script.indexOf("\nfi\n", start);
        assertThat(start).as("bloc catalogue de l'init-container").isPositive();
        String block = "umask 077\nmkdir -p /workspace/secrets\n" + script.substring(start, end + 4)
                + "unset RUN_TOKEN RUN_TOKEN_RES CATALOG_AUTH\n";
        Map<String, String> env = new HashMap<>();
        env.put("RUN_TOKEN", runToken);
        env.put("RUN_TOKEN_RES", response);
        return exec(List.of("sh"), redirect(block), env);
    }

    /** La réponse de {@code POST /iceberg/<t>/run-token} en mode jdbc (bloc {@code catalog} : la façade). */
    private String jdbcResponse(String runToken) {
        tools.jackson.databind.node.ObjectNode r = this.json.createObjectNode().put("token", runToken);
        r.putObject("catalog").put("namespace", "t_energie_demo").put("mode", "jdbc")
                .put("uri", "http://graal-api.graal.svc.cluster.local:8080/iceberg/energie-demo").put("token", runToken);
        return this.json.writeValueAsString(r);
    }

    private Result runInit(String runToken) throws Exception {
        return runInit(runToken, runToken.isEmpty() ? "" : jdbcResponse(runToken));
    }

    private Result runBash(String script, String probe) throws Exception {
        return exec(List.of("/bin/bash"), redirect(script) + "\n" + probe + "\n", new HashMap<>());
    }

    private String redirect(String script) {
        return script.replace("/workspace/", this.dir.resolve("workspace") + "/")
                .replace("/workspace\n", this.dir.resolve("workspace") + "\n")
                .replace("/tmp/graal-catalog", this.dir.resolve("tmp/graal-catalog").toString())
                .replace("/tmp/graal-iceberg", this.dir.resolve("tmp/graal-iceberg").toString());
    }

    private Result exec(List<String> shell, String script, Map<String, String> env) throws Exception {
        Path file = Files.createTempFile(this.dir, "script", ".sh");
        Files.writeString(file, script, StandardCharsets.UTF_8);
        List<String> command = new java.util.ArrayList<>(shell);
        command.add(file.toString());
        ProcessBuilder builder = new ProcessBuilder(command).directory(this.dir.toFile()).redirectErrorStream(true);
        builder.environment().putAll(env);
        Process process = builder.start();
        process.getOutputStream().close();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("le script se termine").isTrue();
        return new Result(process.exitValue(), output);
    }

    private static boolean onPath(String binary) {
        return Arrays.stream(String.valueOf(System.getenv("PATH")).split(File.pathSeparator))
                .anyMatch(p -> Files.isExecutable(Path.of(p, binary)));
    }

    private record Result(int exit, String output) {
        List<String> lines(String prefix) {
            return output.lines().filter(l -> l.startsWith(prefix)).map(l -> l.substring(prefix.length())).toList();
        }
    }
}

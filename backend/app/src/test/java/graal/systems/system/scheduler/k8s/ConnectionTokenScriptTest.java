package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.testing.FakeOAuthServer;
import graal.systems.common.FreemarkerRenderer;
import graal.systems.system.BashOptions;
import graal.systems.system.ConnectionBinding;
import graal.systems.system.DataConnection;
import graal.systems.system.OAuthTokens;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * ADR 0112 : le script de l'init-container {@code connection-token}, EXTRAIT du Job rendu par {@code job.yaml.ftl},
 * joué en vrai bash (curl, jq) avec l'environnement que le pod recevrait — les {@code secretKeyRef} remplacés par les
 * valeurs du Secret du run — contre de faux fournisseurs OAuth en HTTPS ({@link FakeOAuthServer}, certificat du test
 * par {@code CURL_CA_BUNDLE}). Les deux modes : {@code client_credentials} (Entra) et l'assertion RS256 signée par
 * graal-api (Google), que le serveur VÉRIFIE avec la clé publique. Puis le fragment {@code secrets.env.sh.ftl} exporte
 * les jetons dans l'environnement du programme. Un refus est nommé (statut, code OAuth), sans le secret ni le corps.
 */
class ConnectionTokenScriptTest {

    private static final Path BASH = Path.of("/bin/bash");
    private static final String SCOPE = "https://graph.microsoft.com/.default";
    private static final String GA_SCOPE = "https://www.googleapis.com/auth/analytics.readonly";
    private static final String ISSUER = "graal-ga@projet-c360.iam.gserviceaccount.com";
    private static final String CLIENT_SECRET = String.join("-", "secret", "client", "entra", "jamais", "imprime");

    @TempDir
    Path dir;
    private FakeOAuthServer entra;
    private FakeOAuthServer google;
    private SelfSignedCertificate serviceAccount;

    @BeforeEach
    void start() throws Exception {
        assumeTrue(Files.isExecutable(BASH), "bash absent");
        assumeTrue(tool("curl", "--version") && tool("jq", "--version"), "curl ou jq absent (outils de l'image toolbox)");
        this.entra = new FakeOAuthServer().expectClientCredentials("client-graph", CLIENT_SECRET, SCOPE);
        this.serviceAccount = SelfSignedCertificate.generate(List.of("compte.test"), Instant.now());
        this.google = new FakeOAuthServer().expectJwtBearer(this.serviceAccount.certificatePem(), ISSUER, GA_SCOPE, null);
        Path ca = this.dir.resolve("ca.pem");
        Files.writeString(ca, this.entra.certificatePem() + this.google.certificatePem());
    }

    @AfterEach
    void stop() {
        if (this.entra != null) {
            this.entra.close();
        }
        if (this.google != null) {
            this.google.close();
        }
    }

    private static boolean tool(String... command) {
        try {
            Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private DataConnection graph(String clientSecretExpected) {
        DataConnection c = new DataConnection();
        c.setId("graph");
        c.setType("http");
        c.setBaseUrl("https://graph.microsoft.com");
        c.setAuthType(DataConnection.OAUTH2_CLIENT_CREDENTIALS);
        c.setTokenUrl(this.entra.tokenUrl());
        c.setClientId("client-graph");
        c.setScope(SCOPE);
        return c;
    }

    private DataConnection analytics() {
        DataConnection c = new DataConnection();
        c.setId("ga");
        c.setType("http");
        c.setBaseUrl("https://analyticsdata.googleapis.com");
        c.setAuthType(DataConnection.OAUTH2_JWT_BEARER);
        c.setTokenUrl(this.google.tokenUrl());
        c.setScope(GA_SCOPE);
        return c;
    }

    /** Les liaisons GRAPH (client_credentials, secret donné) et GA (assertion signée par la clé du compte de service). */
    private ConnectionBindings.Resolved resolved(String clientSecret) {
        DataConnection graph = graph(clientSecret);
        DataConnection ga = analytics();
        ConnectionBinding g = new ConnectionBinding("graph", "source", "GRAPH");
        ConnectionBinding a = new ConnectionBinding("ga", "source", "DESTINATION__GA");
        String assertion = OAuthTokens.credential(ga, FakeOAuthServer.serviceAccountJson(this.serviceAccount.privateKeyPem(), ISSUER, "kid-1"), Instant.now());
        List<ConnectionBindings.Variable> variables = new ArrayList<>(ConnectionBindings.oauthVariables(g, graph, "client-graph"));
        variables.addAll(ConnectionBindings.oauthVariables(a, ga, ISSUER));
        return new ConnectionBindings.Resolved(variables, Set.of(), List.of(
                new ConnectionBindings.TokenRequest("GRAPH", OAuthTokens.grantType(graph), graph.getTokenUrl(), "client-graph", SCOPE, clientSecret),
                new ConnectionBindings.TokenRequest("DESTINATION__GA", OAuthTokens.grantType(ga), ga.getTokenUrl(), ISSUER, GA_SCOPE, assertion)));
    }

    record Run(int exit, String output) {
    }

    /** Le Job rendu ; le script et l'environnement de {@code connection-token} ; bash avec ces valeurs. */
    @SuppressWarnings("unchecked")
    private Run runInitContainer(ConnectionBindings.Resolved resolved, Path tokens) throws Exception {
        BashOptions options = new BashOptions();
        options.setDockerImage("registry.example.com/graal-runtime/python:3.11");
        options.setLines(List.of("echo bonjour"));
        options.setInstanceType("Standard_General_G4_v1");
        Map<String, Object> root = TemplateComplianceTest.model(options);
        root.put("runCredentialsSecret", "key-run-credentials");
        root.put(ConnectionBindings.MODEL, resolved.model());
        String rendered = IOUtils.toString(new FreemarkerRenderer(Optional.empty())
                .renderFromTemplate("job.yaml.ftl", TemplateTypes.withJobType(root)), StandardCharsets.UTF_8);
        Map<String, Object> document = (Map<String, Object>) new Yaml(new SafeConstructor(new LoaderOptions())).load(rendered);
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) ((Map<String, Object>) document.get("spec")).get("template")).get("spec");
        Map<String, Object> init = ((List<Map<String, Object>>) pod.get("initContainers")).stream()
                .filter(c -> "connection-token".equals(c.get("name"))).findFirst().orElseThrow();
        List<String> command = (List<String>) init.get("command");
        assertThat(command.subList(0, 2)).containsExactly("/bin/bash", "-c");
        Path script = this.dir.resolve("connection-token.sh");
        Files.writeString(script, command.get(2), StandardCharsets.UTF_8);

        Map<String, String> secretData = resolved.secretData();
        ProcessBuilder builder = new ProcessBuilder(BASH.toString(), script.toString()).directory(this.dir.toFile()).redirectErrorStream(true);
        Map<String, String> env = builder.environment();
        String path = env.get("PATH");
        env.clear();
        env.put("PATH", path);
        env.put("HOME", this.dir.toString());
        env.put("CURL_CA_BUNDLE", this.dir.resolve("ca.pem").toString());
        env.put("GRAAL_OAUTH_OUT", tokens.toString());
        for (Map<String, Object> e : (List<Map<String, Object>>) init.get("env")) {
            String name = String.valueOf(e.get("name"));
            if (e.containsKey("value")) {
                env.put(name, String.valueOf(e.get("value")));
            } else {
                Map<String, Object> ref = (Map<String, Object>) ((Map<String, Object>) e.get("valueFrom")).get("secretKeyRef");
                assertThat(ref).containsEntry("name", "key-run-credentials");
                env.put(name, secretData.get(String.valueOf(ref.get("key"))));
            }
        }
        Process p = builder.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(p.waitFor(90, TimeUnit.SECONDS)).isTrue();
        return new Run(p.exitValue(), out);
    }

    /** Le fragment des run.sh de la plateforme, sur le dossier des jetons : l'environnement exporté. */
    private Map<String, String> exported(Path tokens) throws Exception {
        String fragment = new FreemarkerRenderer(Optional.empty()).renderFromTemplateAsString("secrets.env.sh.ftl", Map.of())
                .replace("/var/run/graal-connection-tokens", tokens.toString())
                .replace("/workspace", this.dir.resolve("workspace").toString());
        Path file = this.dir.resolve("run.sh");
        Files.writeString(file, fragment + "\nenv | LC_ALL=C sort | sed 's/^/ENV /'\n", StandardCharsets.UTF_8);
        Map<String, String> exported = new LinkedHashMap<>();
        for (String shell : new String[]{BASH.toString(), "/bin/sh"}) {
            ProcessBuilder builder = new ProcessBuilder(shell, file.toString()).directory(this.dir.toFile()).redirectErrorStream(true);
            // Un environnement propre : seul ce que le fragment exporte (et PATH) doit apparaître.
            String path = builder.environment().get("PATH");
            builder.environment().clear();
            builder.environment().put("PATH", path);
            Process p = builder.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as(shell + "\n" + out).isZero();
            Map<String, String> env = new LinkedHashMap<>();
            out.lines().filter(l -> l.startsWith("ENV ")).forEach(l -> {
                int eq = l.indexOf('=');
                env.put(l.substring(4, eq), l.substring(eq + 1));
            });
            env.keySet().removeIf(k -> !k.contains("TOKEN") && !k.contains("AUTH_HEADER"));
            if (!exported.isEmpty()) {
                assertThat(env).as("sh comme bash").isEqualTo(exported);
            }
            exported.putAll(env);
        }
        return exported;
    }

    @Test
    @DisplayName("les deux modes : jetons obtenus (assertion vérifiée par la clé publique), fichiers 0440, exportés par le run.sh")
    void bothModesObtainATokenAndTheRunReadsIt() throws Exception {
        Path tokens = Files.createDirectories(this.dir.resolve("tokens"));
        Run run = runInitContainer(resolved(CLIENT_SECRET), tokens);
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.output()).contains("connection-token: GRAPH_TOKEN obtained, valid 3599 s",
                        "connection-token: DESTINATION__GA__TOKEN obtained")
                .doesNotContain(CLIENT_SECRET).doesNotContain(this.entra.accessToken()).doesNotContain(this.google.accessToken());

        assertThat(this.entra.tokenRequests()).singleElement().satisfies(form -> assertThat(form).containsExactly(
                Map.entry("grant_type", "client_credentials"), Map.entry("client_id", "client-graph"), Map.entry("scope", SCOPE),
                Map.entry("client_secret", CLIENT_SECRET)));
        assertThat(this.google.verifiedAssertions()).as("assertion RS256 vérifiée par la clé publique du compte de service").hasSize(1);
        assertThat(this.google.tokenRequests().getFirst()).containsOnlyKeys("grant_type", "assertion");

        assertThat(Files.readString(tokens.resolve("GRAPH_TOKEN"))).isEqualTo(this.entra.accessToken());
        assertThat(Files.readString(tokens.resolve("GRAPH_AUTH_HEADER"))).isEqualTo("Bearer " + this.entra.accessToken());
        assertThat(Files.readString(tokens.resolve("DESTINATION__GA__AUTH_HEADER"))).isEqualTo("Bearer " + this.google.accessToken());
        long expires = Long.parseLong(Files.readString(tokens.resolve("GRAPH_TOKEN_EXPIRES_AT")));
        assertThat(expires).isBetween(Instant.now().getEpochSecond() + 3500, Instant.now().getEpochSecond() + 3600);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(tokens.resolve("GRAPH_TOKEN")))).isEqualTo("r--r-----");
        try (var listing = Files.list(tokens)) {
            assertThat(listing.map(f -> f.getFileName().toString())).containsExactlyInAnyOrder("GRAPH_TOKEN", "GRAPH_AUTH_HEADER",
                    "GRAPH_TOKEN_EXPIRES_AT", "DESTINATION__GA__TOKEN", "DESTINATION__GA__AUTH_HEADER", "DESTINATION__GA__TOKEN_EXPIRES_AT");
        }

        Map<String, String> env = exported(tokens);
        assertThat(env).containsEntry("GRAPH_TOKEN", this.entra.accessToken())
                .containsEntry("GRAPH_AUTH_HEADER", "Bearer " + this.entra.accessToken())
                .containsEntry("DESTINATION__GA__TOKEN", this.google.accessToken())
                .containsEntry("GRAPH_TOKEN_EXPIRES_AT", String.valueOf(expires))
                .doesNotContainKey("GRAAL_TOKEN_FILE");
    }

    @Test
    @DisplayName("panne passagère (503) : nouvelle tentative, puis jeton")
    void retriesATransientFailure() throws Exception {
        this.entra.failNext(1, 503);
        Path tokens = Files.createDirectories(this.dir.resolve("tokens"));
        Run run = runInitContainer(resolved(CLIENT_SECRET), tokens);
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(this.entra.tokenRequests()).hasSize(2);
        assertThat(Files.readString(tokens.resolve("GRAPH_TOKEN"))).isEqualTo(this.entra.accessToken());
    }

    @Test
    @DisplayName("secret refusé : échec nommé (statut, code OAuth), sans le secret ni le corps, aucun jeton écrit, aucune nouvelle tentative")
    void aRefusalIsNamedWithoutTheSecret() throws Exception {
        Path tokens = Files.createDirectories(this.dir.resolve("tokens"));
        String wrong = String.join("-", "mauvais", "secret", "client", "a", "taire");
        Run run = runInitContainer(resolved(wrong), tokens);
        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("connection-token: GRAPH_TOKEN: the token endpoint answered HTTP 401 (invalid_client)")
                .doesNotContain(wrong).doesNotContain(FakeOAuthServer.REFUSAL_DETAIL);
        assertThat(this.entra.tokenRequests()).hasSize(1);
        try (var listing = Files.list(tokens)) {
            assertThat(listing).isEmpty();
        }
    }
}

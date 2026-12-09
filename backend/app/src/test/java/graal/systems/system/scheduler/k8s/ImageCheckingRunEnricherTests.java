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

import tools.jackson.databind.ObjectMapper;
import graal.systems.system.DockerOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.core.Secret;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith({SpringExtension.class})
@ContextConfiguration
public class ImageCheckingRunEnricherTests {

    @MockitoBean
    private SecretManagerInputPort secretManagerInputPort;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        this.tenant = new Tenant();

        Mockito.reset(this.secretManagerInputPort);
    }

    @AfterEach
    public void after() {
        Mockito.verifyNoMoreInteractions(this.secretManagerInputPort);
    }

    // ── Un registre simulé, local : la vérification ne dépend plus de Docker Hub ni d'Azure ──────
    // Il sert les URL de RegistryEndpoints.HTTPS, préfixées par leur hôte : /<hôte>/token…,
    // /<hôte>/oauth2/token…, /<hôte>/v2/<repo>/<image>/manifests/<tag>. Il exige l'en-tête Basic
    // tiré du secret pour le jeton, et ce jeton pour le manifeste.
    private static final String GOOD_BASIC = "Basic " + Base64.getEncoder().encodeToString(
            "graalsystems:changeme-test-registry-password".getBytes(StandardCharsets.UTF_8));
    private static final String AZURE_BASIC = "Basic " + Base64.getEncoder().encodeToString(
            "example:changeme-test-registry-password".getBytes(StandardCharsets.UTF_8));
    private static final java.util.Set<String> KNOWN = java.util.Set.of(
            "/registry-1.docker.io/v2/library/alpine/manifests/latest",
            "/example.azurecr.io/v2/example-streamlit-dev/manifests/latest");

    private static com.sun.net.httpserver.HttpServer registry;
    private static final java.util.List<String> CALLS = new java.util.concurrent.CopyOnWriteArrayList<>();

    @org.junit.jupiter.api.BeforeAll
    static void startRegistry() throws java.io.IOException {
        registry = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        registry.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            CALLS.add(path);
            int status;
            String body;
            if (path.equals("/auth.docker.io/token") || path.equals("/example.azurecr.io/oauth2/token")) {
                boolean ok = GOOD_BASIC.equals(authorization) || AZURE_BASIC.equals(authorization);
                status = ok ? 200 : 401;
                body = ok ? "{\"token\":\"jeton\",\"access_token\":\"jeton\"}" : "{}";
            } else if (path.contains("/manifests/")) {
                status = !"Bearer jeton".equals(authorization) ? 401 : KNOWN.contains(path) ? 200 : 404;
                body = status == 200 ? "{\"schemaVersion\":2}" : "{}";
            } else {
                status = 404;
                body = "{}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", status == 200 && path.contains("/manifests/")
                    ? "application/vnd.docker.distribution.manifest.v2+json" : "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        registry.start();
    }

    @org.junit.jupiter.api.AfterAll
    static void stopRegistry() {
        registry.stop(0);
    }

    /** Les vraies URL (RegistryEndpoints.HTTPS), servies par le registre simulé. */
    private static final RegistryEndpoints LOCAL = new RegistryEndpoints() {
        private String local(String https) {
            return https.replaceFirst("^https://", "http://127.0.0.1:" + registry.getAddress().getPort() + "/");
        }

        @Override
        public String token(String r, String repo, String image) {
            return local(RegistryEndpoints.HTTPS.token(r, repo, image));
        }

        @Override
        public String manifest(String r, String repo, String image, String tag) {
            return local(RegistryEndpoints.HTTPS.manifest(r, repo, image, tag));
        }
    };

    private Mono<Tuple2<Job, JobRun>> check(String image, String auths) {
        Secret secret = new Secret();
        secret.setData(Base64.getEncoder().encodeToString(auths.getBytes(StandardCharsets.UTF_8)));
        Mockito.when(this.secretManagerInputPort.findSecretById(this.tenant, "key-1")).thenReturn(Mono.just(secret));
        ImageCheckingRunEnricher enricher = new ImageCheckingRunEnricher(new ObjectMapper(), this.secretManagerInputPort).withEndpoints(LOCAL);
        enricher.init();
        Job job = new Job();
        DockerOptions options = new DockerOptions();
        options.setImage(image);
        options.setCredentials("key-1");
        job.setOptions(options);
        return enricher.verifyAndPrepareForRun(this.tenant, job, new JobRun());
    }

    private static final String DOCKER_AUTHS = """
            {"auths": {"https://index.docker.io/v1/": {"username": "graalsystems", "password": "changeme-test-registry-password"}}}
            """;
    private static final String AZURE_AUTHS = """
            {"auths": {"example.azurecr.io": {"username": "example", "password": "changeme-test-registry-password"}}}
            """;

    /** Lot L04 : sans credentials (règle 9), aucun secret lu, aucun registre interrogé — l'image part avec le secret de pull de la plateforme. */
    @Test
    public void docker_withoutCredentials_isNotChecked() {
        ImageCheckingRunEnricher enricher = new ImageCheckingRunEnricher(new ObjectMapper(), this.secretManagerInputPort).withEndpoints(LOCAL);
        enricher.init();
        Job job = new Job();
        DockerOptions options = new DockerOptions();
        options.setImage("registry.example.com/graal-runtime/toolbox:3.21");
        job.setOptions(options);
        CALLS.clear();
        StepVerifier.create(enricher.verifyAndPrepareForRun(this.tenant, job, new JobRun())).expectNextCount(1).verifyComplete();
        Mockito.verifyNoInteractions(this.secretManagerInputPort);
        assertThat(CALLS).isEmpty();
    }

    @Test
    public void docker_ok() {
        StepVerifier.create(check("alpine", DOCKER_AUTHS)).expectNextCount(1).verifyComplete();
        assertThat(CALLS).contains("/auth.docker.io/token", "/registry-1.docker.io/v2/library/alpine/manifests/latest");
        Mockito.verify(this.secretManagerInputPort).findSecretById(this.tenant, "key-1");
    }

    @Test
    public void docker_ko() {
        StepVerifier.create(check("unkon/uink", DOCKER_AUTHS))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("IMAGE_NOT_FOUND"))
                .verify();
        Mockito.verify(this.secretManagerInputPort).findSecretById(this.tenant, "key-1");
    }

    @Test
    public void azure_ok() {
        StepVerifier.create(check("example.azurecr.io/example-streamlit-dev:latest", AZURE_AUTHS)).expectNextCount(1).verifyComplete();
        assertThat(CALLS).contains("/example.azurecr.io/oauth2/token");
        Mockito.verify(this.secretManagerInputPort).findSecretById(this.tenant, "key-1");
    }

    @Test
    public void azure_ko() {
        StepVerifier.create(check("example.azurecr.io/uink:latest", AZURE_AUTHS))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("IMAGE_NOT_FOUND"))
                .verify();
        Mockito.verify(this.secretManagerInputPort).findSecretById(this.tenant, "key-1");
    }

    @Test
    @org.junit.jupiter.api.DisplayName("de mauvais identifiants sont refusés au jeton : IMAGE_PROTECTED_OR_NOT_FOUND")
    public void docker_badCredentials() {
        StepVerifier.create(check("alpine", DOCKER_AUTHS.replace("changeme-test-registry-password", "faux")))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("IMAGE_PROTECTED"))
                .verify();
        Mockito.verify(this.secretManagerInputPort).findSecretById(this.tenant, "key-1");
    }

    @Test
    public void test() {

        assertThat(ImageCheckingRunEnricher.URL.matcher("registry.example.com/org/image-name").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("registry/org/image-name").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("registry/image-name").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("image-name").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("registry.example.com/org/image-name:version").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("registry/org/image-name:version").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("registry/image-name:version").find()).isTrue();
        assertThat(ImageCheckingRunEnricher.URL.matcher("image-name:version").find()).isTrue();

    }

    @Test
    public void parse() {

        assertThat(ImageCheckingRunEnricher.parse("registry.example.com/org/image-name")).isEqualTo(Tuples.of("registry.example.com", "org", "image-name", "latest"));
        assertThat(ImageCheckingRunEnricher.parse("registry/org/image-name")).isEqualTo(Tuples.of("registry", "org", "image-name", "latest"));
        assertThat(ImageCheckingRunEnricher.parse("registry.example.com/org/image-name:version")).isEqualTo(Tuples.of("registry.example.com", "org", "image-name", "version"));
        assertThat(ImageCheckingRunEnricher.parse("registry/org/image-name:version")).isEqualTo(Tuples.of("registry", "org", "image-name", "version"));
        assertThat(ImageCheckingRunEnricher.parse("image-name:version")).isEqualTo(Tuples.of("registry-1.docker.io", "library", "image-name", "version"));
        assertThat(ImageCheckingRunEnricher.parse("org/image-name:version")).isEqualTo(Tuples.of("registry-1.docker.io", "org", "image-name", "version"));
        assertThat(ImageCheckingRunEnricher.parse("org/image-name")).isEqualTo(Tuples.of("registry-1.docker.io", "org", "image-name", "latest"));
        assertThat(ImageCheckingRunEnricher.parse("image-name")).isEqualTo(Tuples.of("registry-1.docker.io", "library", "image-name", "latest"));

        assertThat(ImageCheckingRunEnricher.parse("example.azurecr.io/example-streamlit-dev:latest")).isEqualTo(Tuples.of("example.azurecr.io", "", "example-streamlit-dev", "latest"));

    }
}

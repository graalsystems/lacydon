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

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import graal.systems.system.*;
import graal.systems.system.adapter.RunEnricher;
import graal.systems.system.port.SecretManagerInputPort;
import graal.systems.core.Tenant;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ClientCodecConfigurer;
import org.springframework.http.codec.json.JacksonJsonDecoder;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.http.codec.json.JacksonJsonEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuple4;
import reactor.util.function.Tuples;

import jakarta.annotation.PostConstruct;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ImageCheckingRunEnricher implements RunEnricher {

    private final ObjectMapper objectMapper;
    private final SecretManagerInputPort secretManagerInputPort;
    private WebClient webClient;

    /** Les URL du registre ; un test les dirige vers un registre simulé ({@link #withEndpoints}). */
    private RegistryEndpoints endpoints = RegistryEndpoints.HTTPS;

    ImageCheckingRunEnricher withEndpoints(RegistryEndpoints endpoints) {
        this.endpoints = endpoints;
        return this;
    }

    @PostConstruct
    public void init() {
        this.webClient = this.buildWebClient();
    }

    public WebClient buildWebClient() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 20000)
                .responseTimeout(Duration.ofMillis(20000))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(20000, TimeUnit.MILLISECONDS))
                                .addHandlerLast(new WriteTimeoutHandler(20000, TimeUnit.MILLISECONDS)))
                .httpResponseDecoder(spec -> spec.maxHeaderSize(32 * 1024)) // 32kb for headers
                .followRedirect(true);

        return WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .exchangeStrategies(ExchangeStrategies.builder().codecs(this::acceptedCodecs).build())
                .build();
    }

    private void acceptedCodecs(ClientCodecConfigurer clientCodecConfigurer) {
        // Spring Framework 7 : Jackson2JsonEncoder / Jackson2JsonDecoder existent encore mais sont
        // adosses a Jackson 2 (com.fasterxml.jackson.databind.ObjectMapper). Les codecs Jackson 3
        // sont JacksonJsonEncoder / JacksonJsonDecoder, qui prennent un
        // tools.jackson.databind.json.JsonMapper.
        JsonMapper jsonMapper = JsonMapper.builder().build();
        MediaType dockerManifestV1 = MediaType.valueOf("application/vnd.docker.distribution.manifest.v1+prettyjws");
        clientCodecConfigurer.customCodecs().register(new JacksonJsonEncoder(jsonMapper, dockerManifestV1));
        clientCodecConfigurer.customCodecs().register(new JacksonJsonDecoder(jsonMapper, dockerManifestV1));
    }

    public static Pattern URL = Pattern.compile("^(?<registry>(?:(?=[^:\\/]{1,253})(?!-)[a-zA-Z0-9-]{1,63}(?<!-)(?:\\.(?!-)[a-zA-Z0-9-]{1,63}(?<!-))*)(?::[0-9]{1,5})?/)?((?![._-])(?<repo>(?:[a-z0-9._-]*))(?<![._-])(?:/(?![._-])(?<image>[a-z0-9._-]*)(?<![._-]))*)(?::(?![.-])(?<tag>[a-zA-Z0-9_.-]{1,128}))?$");

    public static Tuple4<String, String, String, String> parse(String url) {
        Matcher matcher = URL.matcher(url);
        if (!matcher.matches()) {
            throw StandardErrorCodes.INVALID_IMAGE.wrapAsException(url);
        }
        String registry = matcher.group("registry");
        String repo = matcher.group("repo");
        String image = matcher.group("image");
        String tag = matcher.group("tag");

        if (image == null) {
            image = repo;
            repo = null;
        }

        if (tag == null) {
            tag = "latest";
        }

        if (repo == null && registry != null) {
            if (!registry.contains(".")) {
                repo = registry;
                registry = null;
            }
        }

        if (repo == null) {
            if (registry == null || registry.contains("docker.io")) {
                repo = "library";
            }
        } else {
            repo = repo.endsWith("/") ? repo.substring(0, repo.length() - 1) : repo;
        }

        if (registry == null) {
            registry = "registry-1.docker.io";
        } else {
            registry = registry.endsWith("/") ? registry.substring(0, registry.length() - 1) : registry;
        }

        return Tuples.of(
                registry != null ? registry : "",
                repo != null ? repo : "",
                image != null ? image : "",
                tag != null ? tag : ""
        );
    }

    @Override
    public boolean isSupported(Tenant tenant, WithTargetAndMetadata withTargetAndMetadata) {
        return true;
    }

    @Override
    public Mono<Tuple2<Job, JobRun>> verifyAndPrepareForRun(Tenant tenant, Job job, JobRun jobRun) {

        // Lot L04 (2026-10-10) : un job docker sans `credentials` (les seuls que l'API accepte désormais,
        // règle 9) tire son image d'un registre autorisé avec le secret de pull de la plateforme : rien à
        // vérifier ici. Avant, `findSecretById(null)` sortait en 400 MISSING_PARAMETER « resource_id » à
        // chaque lancement — aucun job docker n'avait jamais pu partir (run k3d du 2026-10-10).
        if (job.getOptions() instanceof DockerOptions options && org.apache.commons.lang3.StringUtils.isBlank(options.getCredentials())) {
            return Mono.just(Tuples.of(job, jobRun));
        }
        if (job.getOptions() instanceof DockerOptions options) {
            return this.secretManagerInputPort.findSecretById(tenant, options.getCredentials())
                    .switchIfEmpty(Mono.error(StandardErrorCodes.IMAGE_INVALID_CREDENTIALS.wrapAsException()))
                    .flatMap(secret -> {
                        String authHeader;
                        try {
                            JsonNode jsonNode = this.objectMapper.readTree(new String(Base64.getDecoder().decode(secret.getData()), StandardCharsets.UTF_8));
                            JsonNode firstAuth = jsonNode.get("auths").get(jsonNode.get("auths").propertyNames().iterator().next());
                            authHeader = firstAuth.get("username").asText() + ":" + firstAuth.get("password").asText();
                            authHeader = Base64.getEncoder().encodeToString(authHeader.getBytes(StandardCharsets.UTF_8));
                        } catch (JacksonException e) {
                            log.warn("Can not prepare auth header for Docker registry", e);
                            return Mono.error(StandardErrorCodes.IMAGE_INVALID_CREDENTIALS.wrapAsException());
                        }

                        String image = options.getImage();

                        // should be docker.io/library/ubuntu:latest
                        // or library/ubuntu:latest, or throw exception
                        Tuple4<String, String, String, String> dockerInfo = parse(image);

                        String repo = dockerInfo.getT2();
                        String registry = dockerInfo.getT1();
                        String tag = dockerInfo.getT4();

                        image = dockerInfo.getT3();

                        String url = this.endpoints.manifest(registry, repo, image, tag);
                        log.debug("Checking image {}", url);

                        String auth = this.endpoints.token(registry, repo, image);

                        log.debug("Getting token from {}", auth);

                        Mono<String> tokenMono = this.webClient
                                .get()
                                .uri(auth)
                                .header("Authorization", "Basic " + authHeader)
                                .retrieve()
                                .onStatus(httpStatus ->
                                                httpStatus.value() != 200,
                                        r -> Mono.error(StandardErrorCodes.IMAGE_PROTECTED_OR_NOT_FOUND.wrapAsException(url)))
                                .toEntity(JsonNode.class)
                                .map(r -> {
                                    log.debug("Got auth {}", r.getBody());
                                    if (registry.contains("docker.io")) {
                                        return r.getBody().get("token").asText();
                                    } else {
                                        return r.getBody().get("access_token").asText();
                                    }
                                });

                        return tokenMono
                                .flatMap(token -> this.webClient
                                        .get()
                                        .uri(url)
                                        .header("Authorization", "Bearer " + token)
                                        .accept(MediaType.valueOf("application/vnd.docker.distribution.manifest.v2+json"))
                                        .accept(MediaType.valueOf("application/vnd.docker.distribution.manifest.list.v2+json"))
                                        .accept(MediaType.valueOf("application/vnd.oci.image.index.v1+json"))
                                        .accept(MediaType.valueOf("application/vnd.docker.distribution.manifest.v1+prettyjws"))
                                        .accept(MediaType.valueOf("application/json"))
                                        .accept(MediaType.valueOf("application/vnd.oci.image.manifest.v1+json"))
                                        .retrieve()
                                        .onStatus(httpStatus ->
                                                        httpStatus.value() != 200,
                                                r -> {
                                                    if (r.statusCode().value() == 404) {
                                                        return Mono.error(StandardErrorCodes.IMAGE_NOT_FOUND.wrapAsException(url));
                                                    }
                                                    if (r.statusCode().value() == 401) {
                                                        return Mono.error(StandardErrorCodes.IMAGE_PROTECTED_OR_NOT_FOUND.wrapAsException(url));
                                                    }
                                                    return Mono.error(StandardErrorCodes.UNKNOWN.wrapAsException());
                                                })
                                        .toEntity(JsonNode.class)
                                        .map(r -> {
                                            log.debug("Got response {}", r.getBody());
                                            return Tuples.of(job, jobRun);
                                        }));
                    });
        }
        return Mono.just(Tuples.of(job, jobRun));
    }
}

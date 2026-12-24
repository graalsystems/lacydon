package graal.systems.system.code.remote;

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

import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.CodeVerifierAdapter;
import graal.systems.core.InternalException;
import graal.systems.core.ServiceUnavailableException;
import graal.systems.core.Tenant;
import graal.systems.core.lowcode.LowCodeLanguages;
import io.netty.channel.ChannelOption;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.ExchangeStrategies;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * Calls the low-code service to validate a DAG.
 *
 * <p><strong>No authentication.</strong> The OAuth2 {@code client_credentials} client that
 * this class carried was used to reach {@code code-api}, the intermediate Java microservice of the
 * legacy, removed from the scope. The low-code service is ClusterIP, with no public route, and the
 * chart mounts no secret into it: it has nothing to verify a token with
 * ({@code docs/adr/0009-lowcode-stateless-service.md}). The OAuth filter was therefore removed rather
 * than repointed — keeping a token where nobody reads it maintains the illusion of a check.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RemoteCodeVerifierAdapterImpl implements CodeVerifierAdapter {

    /**
     * {@code LOWCODE_URL}, the root of the low-code service — <strong>without a path</strong>
     * ({@code http://<release>-lowcode-svc}). The legacy {@code /api/v1} belonged to the
     * gateway and to code-api, not to the Python service, which has no {@code root_path}.
     */
    @Setter
    @Value("${urls.code.url}")
    private String etlUrl;

    private final ObjectMapper objectMapper;

    public WebClient webClient;

    @PostConstruct
    public void init() {
        this.webClient = buildWebClient();
    }

    public WebClient buildWebClient() {
        HttpClient httpClient = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 20000)
                .responseTimeout(Duration.ofMillis(20000))
                .doOnConnected(conn ->
                        conn.addHandlerLast(new ReadTimeoutHandler(20000, TimeUnit.MILLISECONDS))
                                .addHandlerLast(new WriteTimeoutHandler(20000, TimeUnit.MILLISECONDS)))
                .httpResponseDecoder(spec -> spec.maxHeaderSize(32 * 1024)) // 32kb for headers
                .followRedirect(false)
                .doOnError(
                        (r, e) -> log.error("Can not process request", e),
                        (r, e) -> log.error("Can not process response", e));

        final int size = 16 * 1024 * 1024; // 16MB
        final ExchangeStrategies strategies = ExchangeStrategies.builder()
                .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(size))
                .build();

        return WebClient.builder()
                .exchangeStrategies(strategies)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                // The low-code engine logs under the traceId of the graal-api request (trace_id).
                .filter(graal.systems.core.reactive.TraceparentPropagation.filter())
                .build();
    }

    /**
     * Validates a low-code DAG before launching the run.
     *
     * <h2>What changes (S4 brought forward to S3, {@code docs/handoff/J2.md} §2ter)</h2>
     * <p>The call went out as {@code POST {urls.code.url}/code?verify&source=&destination=} in
     * multipart, with a {@code client_credentials} token and an {@code X-Tenant} header. These
     * three things belonged to a service that no longer exists: {@code code-api}, the
     * intermediate Java microservice of the legacy (port 8088), where {@code ?verify} was an
     * internal route discriminant. The Python low-code service has <strong>never</strong> known
     * {@code ?verify} or {@code ?download} ({@code git log -S "?verify"} on low-code: 0
     * commits). Details and proof in {@code lowcode/IMPORT.md} §5 and
     * {@code docs/adr/0009-lowcode-stateless-service.md}.</p>
     *
     * <p>From now on: {@code POST {LOWCODE_URL}/tasks/actions}, JSON,
     * {@code {"type":"verify","language":…,"dag":…}}. <strong>With no authentication header and
     * no {@code X-Tenant}</strong>: the service is ClusterIP, with no public route, and the chart
     * mounts no secret into it — it has nothing to verify a token with. Sending it one
     * would maintain the illusion of a check. Checking the tenant and permissions belongs to
     * graal-api, upstream, and it has already happened by the time we get here.</p>
     *
     * @param destination the job's {@code mode}, translated into a {@code LanguageType} by
     *                    {@link LowCodeLanguages} — {@code ray} is refused here rather than
     *                    coming back as a 422 from low-code
     */
    @Override
    public Mono<Boolean> verify(Tenant tenant, String source, String destination, String program) {
        String language;
        JsonNode dag;
        try {
            language = LowCodeLanguages.requireLanguageFor(destination);
            dag = this.objectMapper.readValue(program, JsonNode.class);
        } catch (InternalException e) {
            return Mono.error(e);
        } catch (Exception e) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage()));
        }

        ObjectNode action = this.objectMapper.createObjectNode();
        action.put("type", "verify");
        action.put("language", language);
        action.set("dag", dag);

        return this.webClient
                .post()
                .uri(this.etlUrl + "/tasks/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON)
                .bodyValue(action)
                .retrieve()
                .onStatus(HttpStatusCode::isError, resp -> Mono.empty())
                .toEntity(JsonNode.class)
                .flatMap(r -> {
                    if (r.getStatusCode().is2xxSuccessful()) {
                        return Mono.just(true);
                    }
                    return Mono.error(toError(r.getStatusCode().value(), r.getBody()));
                })
                .onErrorMap(WebClientRequestException.class, RemoteCodeVerifierAdapterImpl::unavailable);
    }

    /** {@code POST /tasks/actions} {@code type=code}: the archive of the DAG code (sessions, ADR 0042 §5). */
    @Override
    public Mono<byte[]> generate(Tenant tenant, String destination, String program) {
        String language;
        JsonNode dag;
        try {
            language = LowCodeLanguages.requireLanguageFor(destination);
            dag = this.objectMapper.readValue(program, JsonNode.class);
        } catch (InternalException e) {
            return Mono.error(e);
        } catch (Exception e) {
            return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage()));
        }
        ObjectNode action = this.objectMapper.createObjectNode();
        action.put("type", "code");
        action.put("language", language);
        action.set("dag", dag);
        return this.webClient
                .post()
                .uri(this.etlUrl + "/tasks/actions")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(action)
                .retrieve()
                .onStatus(HttpStatusCode::isError, resp -> Mono.empty())
                .toEntity(byte[].class)
                .flatMap(r -> {
                    if (r.getStatusCode().is2xxSuccessful() && r.getBody() != null) {
                        return Mono.just(r.getBody());
                    }
                    JsonNode body = null;
                    try {
                        body = r.getBody() == null ? null : this.objectMapper.readTree(r.getBody());
                    } catch (Exception e) {
                        // body non JSON
                    }
                    return Mono.error(toError(r.getStatusCode().value(), body));
                })
                .onErrorMap(WebClientRequestException.class, RemoteCodeVerifierAdapterImpl::unavailable);
    }

    /** The low-code engine unreachable: 503 {@code SERVICE_UNAVAILABLE}, not an anonymous 500 (2026-10-29). */
    static ServiceUnavailableException unavailable(WebClientRequestException e) {
        log.warn("Low-code engine unreachable: {}", e.getMessage());
        return new ServiceUnavailableException("lowcode");
    }

    /**
     * Low-code answers {@code {"detail": ...}} (FastAPI HTTPException) or
     * {@code {"detail": [{"msg": ...}]}} (pydantic validation, 422). We surface the message, not an
     * "UNKNOWN" that forces reading the pod logs.
     */
    private InternalException toError(int status, JsonNode body) {
        if (body == null) {
            log.warn("Low-code answered {} with an empty body", status);
            return StandardErrorCodes.UNKNOWN.wrapAsException();
        }
        try {
            if (body.has("detail")) {
                JsonNode detail = body.get("detail");
                String message = detail.isArray() && !detail.isEmpty()
                        ? detail.get(0).path("msg").asText(detail.get(0).toString())
                        : detail.asText(detail.toString());
                return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(message);
            }
            if (body.has("message")) {
                return StandardErrorCodes.INVALID_DEFINITION.wrapAsException(body.get("message").asText());
            }
        } catch (Exception e) {
            log.warn("Can not extract message from the low-code answer", e);
        }
        log.warn("Low-code answered {} with an unexpected body", status);
        return StandardErrorCodes.UNKNOWN.wrapAsException();
    }
}

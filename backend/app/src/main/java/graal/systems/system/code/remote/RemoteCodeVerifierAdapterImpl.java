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
 * Appelle le service low-code pour valider un DAG.
 *
 * <p><strong>Aucune authentification.</strong> Le client OAuth2 {@code client_credentials} que
 * cette classe portait servait a joindre {@code code-api}, le microservice Java intermediaire du
 * legacy, retire du perimetre. Le service low-code, lui, est ClusterIP, sans route publique, et le
 * chart ne lui monte aucun secret : il n'a rien pour verifier un jeton
 * ({@code docs/adr/0009-lowcode-service-sans-etat.md}). Le filtre OAuth a donc ete retire plutot
 * que repointe — garder un jeton la ou personne ne le lit entretient l'illusion d'un controle.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class RemoteCodeVerifierAdapterImpl implements CodeVerifierAdapter {

    /**
     * {@code LOWCODE_URL}, la racine du service low-code — <strong>sans chemin</strong>
     * ({@code http://<release>-lowcode-svc}). Le {@code /api/v1} du legacy appartenait a la
     * gateway et au code-api, pas au service Python, qui n'a aucun {@code root_path}.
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
                // Le moteur low-code journalise sous le traceId de la requête de graal-api (trace_id).
                .filter(graal.systems.core.reactive.TraceparentPropagation.filter())
                .build();
    }

    /**
     * Valide un DAG low-code avant de lancer le run.
     *
     * <h2>Ce qui change (S4 anticipe au S3, {@code docs/handoff/J2.md} §2ter)</h2>
     * <p>L'appel partait en {@code POST {urls.code.url}/code?verify&source=&destination=} en
     * multipart, avec un jeton {@code client_credentials} et un en-tete {@code X-Tenant}. Ces
     * trois choses appartenaient a un service qui n'existe plus : {@code code-api}, le
     * microservice Java intermediaire du legacy (port 8088), dont {@code ?verify} etait un
     * discriminant de route interne. Le service low-code Python n'a <strong>jamais</strong> connu
     * ni {@code ?verify}, ni {@code ?download} ({@code git log -S "?verify"} sur le low-code : 0
     * commit). Detail et preuves dans {@code lowcode/IMPORT.md} §5 et
     * {@code docs/adr/0009-lowcode-service-sans-etat.md}.</p>
     *
     * <p>Desormais : {@code POST {LOWCODE_URL}/tasks/actions}, JSON,
     * {@code {"type":"verify","language":…,"dag":…}}. <strong>Sans en-tete d'authentification et
     * sans {@code X-Tenant}</strong> : le service est ClusterIP, sans route publique, et le chart
     * ne lui monte aucun secret — il n'a rien pour verifier un jeton. Lui en envoyer un
     * entretiendrait l'illusion d'un controle. Le controle du locataire et des droits appartient a
     * graal-api, en amont, et il a deja eu lieu quand on arrive ici.</p>
     *
     * @param destination le {@code mode} du job, traduit en {@code LanguageType} par
     *                    {@link LowCodeLanguages} — {@code ray} est refuse ici plutot que de
     *                    revenir en 422 du low-code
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

    /** {@code POST /tasks/actions} {@code type=code} : l'archive du code du DAG (sessions, ADR 0042 §5). */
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
                        // corps non JSON
                    }
                    return Mono.error(toError(r.getStatusCode().value(), body));
                })
                .onErrorMap(WebClientRequestException.class, RemoteCodeVerifierAdapterImpl::unavailable);
    }

    /** Le moteur low-code injoignable : 503 {@code SERVICE_UNAVAILABLE}, pas un 500 anonyme (2026-10-29). */
    static ServiceUnavailableException unavailable(WebClientRequestException e) {
        log.warn("Moteur low-code injoignable : {}", e.getMessage());
        return new ServiceUnavailableException("lowcode");
    }

    /**
     * Le low-code repond {@code {"detail": ...}} (HTTPException FastAPI) ou
     * {@code {"detail": [{"msg": ...}]}} (validation pydantic, 422). On remonte le message, pas un
     * « UNKNOWN » qui oblige a lire les journaux du pod.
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

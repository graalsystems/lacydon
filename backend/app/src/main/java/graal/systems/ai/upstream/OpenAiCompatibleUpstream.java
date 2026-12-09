package graal.systems.ai.upstream;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.LlmProvider;
import graal.systems.ai.adapter.LlmUpstreamAdapter;
import graal.systems.core.reactive.Blocking;
import io.netty.channel.ChannelOption;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * Le client d'un serveur compatible OpenAI (vLLM, Ollama, llama.cpp, TGI…) : {@code POST /chat/completions},
 * {@code POST /embeddings}, {@code GET /models} sous l'URL de base du fournisseur.
 *
 * <h2>Garde réseau</h2>
 * <p>L'URL d'un fournisseur de LOCATAIRE est choisie par son administrateur et appelée DEPUIS graal-api :
 * la boucle locale, le lien local (métadonnées du nœud, 169.254.169.254), l'adresse nulle et la
 * multidiffusion sont refusées à chaque appel, après résolution. Le réseau privé reste permis : c'est là
 * que tourne le serveur de modèles d'un client souverain. Le fournisseur de PLATEFORME, posé par
 * l'opérateur, n'est pas soumis à cette garde. La sortie réseau de graal-api reste bornée par la
 * plateforme (NetworkPolicy du locataire) : une URL hors de ses règles n'aboutit pas.</p>
 */
@Slf4j
@Component
public class OpenAiCompatibleUpstream implements LlmUpstreamAdapter {

    private static final ParameterizedTypeReference<Map<String, Object>> MAP = new ParameterizedTypeReference<>() {
    };
    private static final ParameterizedTypeReference<ServerSentEvent<String>> SSE = new ParameterizedTypeReference<>() {
    };

    private final WebClient client;

    public OpenAiCompatibleUpstream(@Value("${graal.ai.upstream-timeout:PT180S}") java.time.Duration timeout) {
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 10_000)
                .responseTimeout(timeout)
                .followRedirect(false);
        this.client = WebClient.builder()
                .clientConnector(new ReactorClientHttpConnector(http))
                .codecs(c -> c.defaultCodecs().maxInMemorySize(32 * 1024 * 1024))
                .build();
    }

    @Override
    public Mono<Map<String, Object>> chat(LlmProvider provider, String apiKey, Map<String, Object> body) {
        return guard(provider).then(post(provider, apiKey, "/chat/completions", body)
                .retrieve().bodyToMono(MAP))
                .onErrorMap(e -> translate(provider, e));
    }

    @Override
    public Flux<String> chatStream(LlmProvider provider, String apiKey, Map<String, Object> body) {
        return guard(provider).thenMany(post(provider, apiKey, "/chat/completions", body)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .retrieve().bodyToFlux(SSE))
                .mapNotNull(ServerSentEvent::data)
                .map(String::trim)
                .filter(data -> !data.isEmpty() && !"[DONE]".equals(data))
                .onErrorMap(e -> translate(provider, e));
    }

    @Override
    public Mono<Map<String, Object>> embeddings(LlmProvider provider, String apiKey, Map<String, Object> body) {
        return guard(provider).then(post(provider, apiKey, "/embeddings", body)
                        .retrieve().bodyToMono(MAP))
                .onErrorMap(e -> translate(provider, e));
    }

    @Override
    public Mono<List<String>> models(LlmProvider provider, String apiKey) {
        return guard(provider).then(this.client.get().uri(url(provider, "/models"))
                        .headers(h -> auth(h, apiKey))
                        .retrieve().bodyToMono(MAP))
                .map(response -> {
                    List<String> ids = new ArrayList<>();
                    if (response.get("data") instanceof List<?> data) {
                        for (Object item : data) {
                            if (item instanceof Map<?, ?> m && m.get("id") instanceof String id) {
                                ids.add(id);
                            }
                        }
                    }
                    return ids;
                })
                .onErrorMap(e -> translate(provider, e));
    }

    private WebClient.RequestHeadersSpec<?> post(LlmProvider provider, String apiKey, String path, Map<String, Object> body) {
        return this.client.post().uri(url(provider, path))
                .contentType(MediaType.APPLICATION_JSON)
                .headers(h -> auth(h, apiKey))
                .bodyValue(body);
    }

    private static void auth(HttpHeaders headers, String apiKey) {
        if (apiKey != null && !apiKey.isBlank()) {
            headers.setBearerAuth(apiKey);
        }
    }

    static String url(LlmProvider provider, String path) {
        String base = provider.baseUrl().endsWith("/") ? provider.baseUrl().substring(0, provider.baseUrl().length() - 1) : provider.baseUrl();
        return base + path;
    }

    /** La garde réseau des fournisseurs de locataire (voir la classe). */
    Mono<Void> guard(LlmProvider provider) {
        if (provider.platform()) {
            return Mono.empty();
        }
        String host = URI.create(provider.baseUrl()).getHost();
        return Blocking.call(() -> InetAddress.getAllByName(host))
                .onErrorMap(e -> AiException.upstream("upstream_unavailable", "The model server host " + host + " does not resolve"))
                .flatMap(addresses -> {
                    for (InetAddress address : addresses) {
                        if (refused(address)) {
                            return Mono.error(AiException.badRequest("upstream_refused",
                                    "The model server " + host + " resolves to a refused address (loopback, link-local or unspecified)"));
                        }
                    }
                    return Mono.empty();
                });
    }

    static boolean refused(InetAddress address) {
        if (address.isLoopbackAddress() || address.isLinkLocalAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        if (address instanceof Inet6Address) {
            byte[] b = address.getAddress();
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                mapped &= b[i] == 0;
            }
            if (mapped && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) {
                try {
                    return refused(InetAddress.getByAddress(java.util.Arrays.copyOfRange(b, 12, 16)));
                } catch (java.net.UnknownHostException e) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Une panne de l'amont devient une erreur nommée : 502, ou 400 si l'amont refuse la requête. */
    static Throwable translate(LlmProvider provider, Throwable e) {
        if (e instanceof AiException) {
            return e;
        }
        if (e instanceof WebClientResponseException response) {
            int status = response.getStatusCode().value();
            String detail = response.getResponseBodyAsString();
            if (detail.length() > 500) {
                detail = detail.substring(0, 500);
            }
            if (status == 400 || status == 422) {
                return AiException.badRequest("upstream_rejected", "The model server rejected the request: " + detail);
            }
            return AiException.upstream("upstream_error", "The model server " + provider.name() + " answered " + status + ": " + detail);
        }
        if (e instanceof WebClientRequestException || e instanceof TimeoutException || e.getCause() instanceof TimeoutException) {
            return AiException.upstream("upstream_unavailable", "The model server " + provider.name() + " is unreachable: " + e.getMessage());
        }
        log.warn("Passerelle LLM : échec inattendu vers {} ({})", provider.name(), e.toString());
        return AiException.upstream("upstream_error", "The model server " + provider.name() + " failed: " + e.getMessage());
    }
}

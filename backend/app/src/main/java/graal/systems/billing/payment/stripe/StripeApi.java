package graal.systems.billing.payment.stripe;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Map;

/**
 * Le client de l'API REST de Stripe, réduit aux six appels dont graal a besoin (ADR 0036) :
 * recherche et création d'un client, SetupIntent, lecture et détachement d'un PaymentMethod,
 * PaymentIntent. Écrit sur le {@code WebClient} réactif plutôt qu'avec {@code stripe-java} : la
 * bibliothèque pèse 20 Mo pour la version courante, ne fait que du bloquant, et ne se configure (clé,
 * racine de l'API) que par des statiques du processus — un faux serveur de test y serait global.
 *
 * <p>Corps en {@code application/x-www-form-urlencoded} (la seule forme qu'accepte l'API v1),
 * version d'API épinglée par {@code Stripe-Version}, délai de 20 s, aucune nouvelle tentative
 * automatique : un {@code POST /v1/payment_intents} porte une {@code Idempotency-Key} (l'identifiant
 * de la transaction graal) qui rend un rejeu sans double débit.</p>
 */
@Slf4j
public class StripeApi {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final WebClient client;

    public StripeApi(StripeProperties properties) {
        this.client = WebClient.builder()
                .baseUrl(properties.getApiBase())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.getSecretKey())
                .defaultHeader("Stripe-Version", properties.getApiVersion())
                .build();
    }

    /** Une erreur rendue par Stripe : son statut HTTP, son code ({@code card_declined}…) et son message. */
    public static class StripeException extends RuntimeException {
        private final int status;
        private final String code;

        public StripeException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return this.status;
        }

        public String code() {
            return this.code;
        }
    }

    public Mono<JsonNode> get(String path, Map<String, String> query) {
        return this.client.get()
                .uri(builder -> {
                    builder.path(path);
                    query.forEach(builder::queryParam);
                    return builder.build();
                })
                .accept(MediaType.APPLICATION_JSON)
                .exchangeToMono(StripeApi::read)
                .timeout(TIMEOUT);
    }

    public Mono<JsonNode> post(String path, MultiValueMap<String, String> form, String idempotencyKey) {
        WebClient.RequestBodySpec spec = this.client.post().uri(path)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            spec = spec.header("Idempotency-Key", idempotencyKey);
        }
        return spec.body(BodyInserters.fromFormData(form))
                .exchangeToMono(StripeApi::read)
                .timeout(TIMEOUT);
    }

    public static MultiValueMap<String, String> form() {
        return new LinkedMultiValueMap<>();
    }

    private static Mono<JsonNode> read(ClientResponse response) {
        HttpStatusCode status = response.statusCode();
        return response.bodyToMono(String.class)
                .defaultIfEmpty("{}")
                .flatMap(body -> {
                    JsonNode json;
                    try {
                        json = JSON.readTree(body);
                    } catch (RuntimeException e) {
                        return Mono.error(new StripeException(status.value(), "invalid_response", "Stripe answered a non-JSON body"));
                    }
                    if (status.is2xxSuccessful()) {
                        return Mono.just(json);
                    }
                    JsonNode error = json.path("error");
                    String code = text(error, "code");
                    if (code == null) {
                        code = text(error, "type");
                    }
                    String message = text(error, "message");
                    log.warn("Stripe answered {} ({})", status.value(), code);
                    return Mono.error(new StripeException(status.value(), code, message == null ? "Stripe error " + status.value() : message));
                });
    }

    /** Le texte d'un champ, ou {@code null} s'il est absent ou nul. */
    public static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.isMissingNode() ? null : value.asString();
    }
}

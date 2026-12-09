package graal.systems.system.storage.secret.external;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import graal.systems.core.InternalException;
import graal.systems.core.net.DestinationPolicy;
import graal.systems.system.SecretStoreConnection;
import graal.systems.system.adapter.ExternalSecretStoreAdapter;
import io.netty.channel.ChannelOption;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.client.HttpClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * HashiCorp Vault, moteur <strong>KV v2</strong> (ADR 0095), par son API HTTP — le {@code vault-java-driver} hérité,
 * abandonné et qui ne vérifiait pas le certificat, est retiré. Authentification par jeton ou par AppRole (le jeton
 * obtenu est gardé en mémoire jusqu'à la fin de son bail, moins une marge).
 *
 * <p>Une valeur : {@code <mount>/data/<path_prefix>/<locataire>/<id du secret>}, champ {@code value}. Supprimer efface
 * toutes ses versions ({@code DELETE <mount>/metadata/…}). L'adresse passe la garde de destination de graal-api à
 * CHAQUE appel ({@link DestinationPolicy}, {@code graal.connections.allowed-cidrs} pour un Vault sur adresse privée).
 * HTTPS exigé.</p>
 */
@Component
public class HashiCorpVaultSecretStoreAdapter implements ExternalSecretStoreAdapter {

    public static final String PROVIDER = "hashicorp-vault";

    static final Set<String> PARAMETERS = Set.of("address", "mount", "path_prefix", "namespace", "auth", "approle_mount", "role_id");
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9_-]{1,64}(/[A-Za-z0-9_-]{1,64}){0,7}");
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9_.-]{1,64}(/[A-Za-z0-9_.-]{1,64}){1,9}");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TOKEN_MARGIN = Duration.ofSeconds(30);

    private final WebClient web;
    private final DestinationPolicy policy;
    private final DestinationPolicy.Resolver resolver;
    private final boolean plainHttpAllowed;
    private final Cache<String, LeasedToken> tokens = CacheBuilder.newBuilder()
            .maximumSize(1_000).expireAfterWrite(12, TimeUnit.HOURS).build();

    record LeasedToken(String token, Instant expires) {
    }

    @Autowired
    public HashiCorpVaultSecretStoreAdapter(@Value("${graal.connections.allowed-cidrs:}") String allowedCidrs) {
        this(DestinationPolicy.of(allowedCidrs), DestinationPolicy.DNS, false);
    }

    /** Tests : une politique et un résolveur choisis, et l'HTTP en clair d'un Vault de développement. */
    HashiCorpVaultSecretStoreAdapter(DestinationPolicy policy, DestinationPolicy.Resolver resolver, boolean plainHttpAllowed) {
        this.policy = policy;
        this.resolver = resolver;
        this.plainHttpAllowed = plainHttpAllowed;
        HttpClient http = HttpClient.create()
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 5_000)
                .responseTimeout(Duration.ofSeconds(15))
                .followRedirect(false);
        this.web = WebClient.builder().clientConnector(new ReactorClientHttpConnector(http)).build();
    }

    @Override
    public String provider() {
        return PROVIDER;
    }

    @Override
    public List<String> storeIdentity() {
        return List.of("address", "mount", "namespace");
    }

    @Override
    public boolean usesAmbientIdentity(SecretStoreConnection connection) {
        return false;
    }

    @Override
    public void validate(SecretStoreConnection c) {
        ExternalSecretStoreErrors.onlyKnown(c.parameters(), PARAMETERS);
        address(c);
        path(c, "mount", "secret");
        path(c, "path_prefix", "graal");
        if (c.parameter("namespace") != null) {
            path(c, "namespace", null);
        }
        String auth = c.parameter("auth", "token");
        switch (auth) {
            case "token" -> {
                if (c.credential("token") == null) {
                    throw ExternalSecretStoreErrors.invalid("auth token requires the credential token");
                }
            }
            case "approle" -> {
                path(c, "approle_mount", "approle");
                if (c.parameter("role_id") == null || c.credential("secret_id") == null) {
                    throw ExternalSecretStoreErrors.invalid("auth approle requires the parameter role_id and the credential secret_id");
                }
            }
            default -> throw ExternalSecretStoreErrors.invalid("auth must be token or approle");
        }
    }

    private URI address(SecretStoreConnection c) {
        String raw = c.parameter("address");
        if (raw == null) {
            throw ExternalSecretStoreErrors.invalid("address is required (https://vault.example:8200)");
        }
        URI uri;
        try {
            uri = URI.create(raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw);
        } catch (IllegalArgumentException e) {
            throw ExternalSecretStoreErrors.invalid("address is not a URL");
        }
        boolean https = "https".equalsIgnoreCase(uri.getScheme());
        boolean http = "http".equalsIgnoreCase(uri.getScheme()) && this.plainHttpAllowed;
        if (!(https || http) || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
            throw ExternalSecretStoreErrors.invalid("address must be https://<host>[:port], without path, user or query");
        }
        return uri;
    }

    private static String path(SecretStoreConnection c, String key, String fallback) {
        String value = c.parameter(key, fallback);
        if (value == null || !PATH.matcher(value).matches()) {
            throw ExternalSecretStoreErrors.invalid(key + " must be a path of letters, digits, - and _");
        }
        return value;
    }

    private String secretPath(SecretStoreConnection c, String secretId) {
        return path(c, "path_prefix", "graal") + "/" + ExternalSecretStoreErrors.safe(c.tenantId()) + "/" + ExternalSecretStoreErrors.safe(secretId);
    }

    // --- appels --------------------------------------------------------------------------------------

    @Override
    public Mono<String> write(SecretStoreConnection c, String secretId, String value) {
        String path = secretPath(c, secretId);
        Map<String, Object> body = Map.of("data", Map.of("value", value));
        return call(c, HttpMethod.POST, path(c, "mount", "secret") + "/data/" + path, body, null).thenReturn(path);
    }

    @Override
    public Mono<String> read(SecretStoreConnection c, String reference) {
        checkReference(reference);
        return call(c, HttpMethod.GET, path(c, "mount", "secret") + "/data/" + reference, null, reference)
                .map(json -> {
                    JsonNode value = json.path("data").path("data").path("value");
                    if (!value.isString()) {
                        throw ExternalSecretStoreErrors.missing(PROVIDER, reference);
                    }
                    return value.asString();
                });
    }

    @Override
    public Mono<Void> delete(SecretStoreConnection c, String reference) {
        checkReference(reference);
        return call(c, HttpMethod.DELETE, path(c, "mount", "secret") + "/metadata/" + reference, null, reference)
                .onErrorResume(e -> e instanceof InternalException ie && ie.getError() != null
                        && "SECRET_STORE_VALUE_MISSING".equals(ie.getError().getCode()), e -> Mono.empty())
                .then();
    }

    @Override
    public Mono<Void> check(SecretStoreConnection c) {
        String probe = "graal-check-" + UUID.randomUUID();
        return write(c, "check", probe)
                .flatMap(ref -> read(c, ref).flatMap(back -> probe.equals(back)
                        ? delete(c, ref)
                        : Mono.error(ExternalSecretStoreErrors.unavailable(PROVIDER, "the probe value read back differs"))));
    }

    private static void checkReference(String reference) {
        // une référence vient de la base (écrite par write) : jamais « .. », jamais un chemin hors du préfixe
        if (reference == null || !REFERENCE.matcher(reference).matches() || reference.contains("..")) {
            throw ExternalSecretStoreErrors.invalid("malformed reference");
        }
    }

    /** Un appel à l'API du Vault, adresse revérifiée, jeton résolu ; le corps JSON de la réponse, vide pour un 204. */
    private Mono<JsonNode> call(SecretStoreConnection c, HttpMethod method, String apiPath, Object body, String reference) {
        URI base = address(c);
        return checkDestination(base)
                .then(Mono.defer(() -> token(c, base)))
                .flatMap(token -> exchange(c, base, method, apiPath, body, token, reference)
                        .onErrorResume(e -> e instanceof InternalException ie && ie.getError() != null
                                        && "SECRET_STORE_DENIED".equals(ie.getError().getCode()) && "approle".equals(c.parameter("auth", "token")),
                                e -> {
                                    // jeton AppRole révoqué ou expiré avant son bail : on le reprendra au prochain appel
                                    this.tokens.invalidate(c.fingerprint());
                                    return Mono.error(e);
                                }));
    }

    private Mono<Void> checkDestination(URI base) {
        return Mono.fromCallable(() -> {
                    try {
                        this.policy.check(base.getHost(), this.resolver);
                    } catch (DestinationPolicy.RefusedDestinationException refused) {
                        throw ExternalSecretStoreErrors.invalid("address refused by the destination policy of graal-api: " + refused.getMessage());
                    }
                    return true;
                })
                .subscribeOn(Schedulers.boundedElastic())
                .then();
    }

    private Mono<JsonNode> exchange(SecretStoreConnection c, URI base, HttpMethod method, String apiPath, Object body,
                                    String token, String reference) {
        WebClient.RequestBodySpec spec = this.web.method(method)
                .uri(base + "/v1/" + apiPath)
                .accept(MediaType.APPLICATION_JSON);
        if (token != null) {
            spec = spec.header("X-Vault-Token", token);
        }
        String namespace = c.parameter("namespace");
        if (namespace != null) {
            spec = spec.header("X-Vault-Namespace", namespace);
        }
        WebClient.RequestHeadersSpec<?> request = body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(JSON.writeValueAsString(body));
        return request.exchangeToMono(response -> {
                    HttpStatusCode status = response.statusCode();
                    if (status.is2xxSuccessful()) {
                        return response.bodyToMono(String.class).defaultIfEmpty("")
                                .map(text -> text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text));
                    }
                    return response.releaseBody().then(Mono.error(ExternalSecretStoreErrors.ofStatus(PROVIDER, status.value(), reference)));
                })
                .onErrorMap(WebClientRequestException.class, e -> ExternalSecretStoreErrors.unavailable(PROVIDER,
                        "cannot connect to " + base.getHost() + " (" + rootName(e) + ")"));
    }

    private Mono<String> token(SecretStoreConnection c, URI base) {
        if (!"approle".equals(c.parameter("auth", "token"))) {
            return Mono.just(c.credential("token"));
        }
        String key = c.fingerprint();
        LeasedToken cached = this.tokens.getIfPresent(key);
        if (cached != null && Instant.now().isBefore(cached.expires())) {
            return Mono.just(cached.token());
        }
        Map<String, Object> login = new LinkedHashMap<>();
        login.put("role_id", c.parameter("role_id"));
        login.put("secret_id", c.credential("secret_id"));
        return exchange(c, base, HttpMethod.POST, "auth/" + path(c, "approle_mount", "approle") + "/login", login, null, null)
                // Vault répond 400 « invalid role or secret ID » à un mauvais identifiant : c'est un refus
                .onErrorMap(e -> e instanceof InternalException ie && ie.getError() != null
                                && "SECRET_STORE_UNAVAILABLE".equals(ie.getError().getCode())
                                && String.valueOf(ie.getError().getMessage()).contains("HTTP 4"),
                        e -> ExternalSecretStoreErrors.denied(PROVIDER, "AppRole login refused (role_id or secret_id)"))
                .map(json -> {
                    String token = json.path("auth").path("client_token").asString(null);
                    if (token == null || token.isBlank()) {
                        throw ExternalSecretStoreErrors.denied(PROVIDER, "AppRole login returned no token");
                    }
                    long lease = json.path("auth").path("lease_duration").asLong(0);
                    Instant expires = lease <= 0 ? Instant.now().plus(Duration.ofMinutes(5))
                            : Instant.now().plusSeconds(lease).minus(TOKEN_MARGIN);
                    this.tokens.put(key, new LeasedToken(token, expires));
                    return token;
                });
    }

    private static String rootName(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName();
    }
}

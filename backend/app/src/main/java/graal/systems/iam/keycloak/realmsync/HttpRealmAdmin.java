package graal.systems.iam.keycloak.realmsync;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * {@link RealmAdmin} par l'API REST d'administration de Keycloak, en JSON brut : le document relu est
 * renvoyé tel quel, champs inconnus compris (aucune perte par une représentation Java plus ancienne
 * que le serveur). Jeton : celui du compte de provisionnement de graal-api (realm {@code master}),
 * fourni par le client d'administration existant. Appels BLOQUANTS : à n'appeler que hors boucle
 * d'événements ({@code Blocking}).
 */
public final class HttpRealmAdmin implements RealmAdmin {

    private final String base;
    private final Supplier<String> token;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public HttpRealmAdmin(String serverUrl, Supplier<String> token, ObjectMapper mapper) {
        this.base = serverUrl.endsWith("/") ? serverUrl.substring(0, serverUrl.length() - 1) : serverUrl;
        this.token = token;
        this.mapper = mapper;
    }

    private String realmPath(String realm) {
        return this.base + "/admin/realms/" + enc(realm);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public List<String> realms() {
        List<String> names = new ArrayList<>();
        get(this.base + "/admin/realms?briefRepresentation=true").filter(JsonNode::isArray).ifPresent(array -> {
            for (JsonNode r : array) {
                String name = r.path("realm").asString("");
                if (!name.isBlank()) {
                    names.add(name);
                }
            }
        });
        return names;
    }

    @Override
    public ObjectNode realm(String realm) {
        return (ObjectNode) get(realmPath(realm)).orElseThrow(() -> new IllegalStateException("realm " + realm + " absent"));
    }

    @Override
    public void updateRealm(String realm, ObjectNode representation) {
        send("PUT", realmPath(realm), representation);
    }

    @Override
    public Optional<ObjectNode> client(String realm, String clientId) {
        return get(realmPath(realm) + "/clients?clientId=" + enc(clientId))
                .filter(JsonNode::isArray)
                .flatMap(array -> {
                    for (JsonNode c : array) {
                        if (clientId.equals(c.path("clientId").asString(""))) {
                            return Optional.of((ObjectNode) c);
                        }
                    }
                    return Optional.empty();
                });
    }

    @Override
    public void updateClient(String realm, String id, ObjectNode representation) {
        send("PUT", realmPath(realm) + "/clients/" + enc(id), representation);
    }

    @Override
    public void createClient(String realm, ObjectNode representation) {
        send("POST", realmPath(realm) + "/clients", representation);
    }

    @Override
    public Optional<ObjectNode> role(String realm, String name) {
        return get(realmPath(realm) + "/roles/" + enc(name)).map(ObjectNode.class::cast);
    }

    @Override
    public void updateRole(String realm, String name, ObjectNode representation) {
        send("PUT", realmPath(realm) + "/roles/" + enc(name), representation);
    }

    @Override
    public void createRole(String realm, ObjectNode representation) {
        send("POST", realmPath(realm) + "/roles", representation);
    }

    private Optional<JsonNode> get(String url) {
        HttpResponse<String> response = exchange(HttpRequest.newBuilder(URI.create(url)).GET());
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        check("GET", url, response);
        return Optional.of(this.mapper.readTree(response.body()));
    }

    private void send(String method, String url, JsonNode body) {
        HttpResponse<String> response = exchange(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body.toString())));
        check(method, url, response);
    }

    private HttpResponse<String> exchange(HttpRequest.Builder request) {
        try {
            return this.http.send(request.header("Authorization", "Bearer " + this.token.get())
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(30)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Keycloak injoignable : " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("appel Keycloak interrompu", e);
        }
    }

    private static void check(String method, String url, HttpResponse<String> response) {
        if (response.statusCode() / 100 != 2) {
            // Jamais le corps : une erreur de Keycloak peut citer la représentation envoyée.
            throw new IllegalStateException(method + " " + url + " → " + response.statusCode());
        }
    }
}

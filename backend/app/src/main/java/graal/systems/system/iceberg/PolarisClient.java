package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Le client d'administration d'Apache Polaris (ADR 0087) : graal-api y parle sous le principal
 * {@code root} (celui que l'outil d'administration amorce), avec un jeton qu'il signe lui-même
 * ({@link IcebergOidcIssuer}) — l'authentification de Polaris est EXTERNE seule, aucun secret de Polaris
 * n'existe. BLOQUANT (HTTP/1.1 du JDK) : appelé sur un fil élastique.
 *
 * <p>Ce que graal-api y fait, et rien d'autre : le catalogue unique, un namespace par locataire, les
 * rôles de catalogue et de principal qui portent la projection du RBAC, les principaux, et
 * l'enregistrement de tables existantes ({@code register}, sans copie). Il ne lit ni n'écrit de données.</p>
 */
@Slf4j
public class PolarisClient {

    /** Une erreur rendue par Polaris : statut et début du corps (jamais un en-tête ni un jeton). */
    public static final class PolarisException extends RuntimeException {
        private final int status;

        PolarisException(String operation, int status, String body) {
            super("Polaris " + operation + " : HTTP " + status + " " + StringUtils.abbreviate(StringUtils.defaultString(body).replaceAll("\\s+", " "), 300));
            this.status = status;
        }

        public int status() {
            return this.status;
        }
    }

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /** Le séparateur des niveaux d'un namespace dans les chemins du catalogue REST d'Iceberg. */
    public static final String NS_SEP = "\u001F";

    private final PolarisSettings settings;
    private final IcebergOidcIssuer issuer;
    private final HttpClient http;
    private volatile String token;
    private volatile Instant tokenExpires = Instant.EPOCH;

    public PolarisClient(PolarisSettings settings, IcebergOidcIssuer issuer) {
        this(settings, issuer, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build());
    }

    PolarisClient(PolarisSettings settings, IcebergOidcIssuer issuer, HttpClient http) {
        this.settings = settings;
        this.issuer = issuer;
        this.http = http;
    }

    // ── Catalogue ──────────────────────────────────────────────────────────────────────────────

    /** Le catalogue (profil de stockage et propriétés compris, jamais de clé : Polaris n'en stocke pas), vide s'il n'existe pas. */
    public Optional<JsonNode> loadCatalog() {
        return optional(() -> call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()), null, "catalogue"));
    }

    public JsonNode createCatalog(ObjectNode catalog) {
        ObjectNode body = JSON.createObjectNode();
        body.set("catalog", catalog);
        return call("POST", "/api/management/v1/catalogs", body, "création du catalogue");
    }

    /** Réécrit les propriétés du catalogue (carte COMPLÈTE), à la version lue : 409 si elle a bougé. */
    public JsonNode updateCatalogProperties(int entityVersion, Map<String, String> properties) {
        ObjectNode body = JSON.createObjectNode();
        body.put("currentEntityVersion", entityVersion);
        ObjectNode p = body.putObject("properties");
        properties.forEach(p::put);
        return call("PUT", "/api/management/v1/catalogs/" + enc(this.settings.catalog()), body, "propriétés du catalogue");
    }

    // ── Namespaces (API du catalogue REST, préfixe = nom du catalogue) ─────────────────────────

    private String catalogPath() {
        return "/api/catalog/v1/" + enc(this.settings.catalog());
    }

    /** Le namespace, vide s'il n'existe pas. */
    public Optional<JsonNode> loadNamespace(String namespace) {
        return optional(() -> call("GET", catalogPath() + "/namespaces/" + enc(namespace), null, "namespace"));
    }

    public JsonNode createNamespace(String namespace, Map<String, String> properties) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("namespace").add(namespace);
        ObjectNode props = body.putObject("properties");
        properties.forEach(props::put);
        return call("POST", catalogPath() + "/namespaces", body, "création du namespace " + namespace);
    }

    public void updateNamespaceProperties(String namespace, Map<String, String> updates) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("removals");
        ObjectNode u = body.putObject("updates");
        updates.forEach(u::put);
        call("POST", catalogPath() + "/namespaces/" + enc(namespace) + "/properties", body, "propriétés du namespace " + namespace);
    }

    /** Les namespaces de premier niveau du catalogue (paginés). */
    public List<String> listNamespaces() {
        return paged(catalogPath() + "/namespaces", "namespaces", "liste des namespaces", ns -> ns.isArray() && ns.size() == 1 ? ns.get(0).asString("") : null);
    }

    /** Les namespaces ENFANTS directs de {@code parent}, niveaux joints par {@link #NS_SEP}. */
    public List<String> listChildNamespaces(String parent) {
        return paged(catalogPath() + "/namespaces?parent=" + enc(parent), "namespaces", "sous-namespaces de " + parent, ns -> {
            List<String> levels = new ArrayList<>();
            ns.forEach(l -> levels.add(l.asString("")));
            return String.join(NS_SEP, levels);
        });
    }

    public List<String> listTables(String namespace) {
        return paged(catalogPath() + "/namespaces/" + enc(namespace) + "/tables", "identifiers", "tables de " + namespace, id -> id.path("name").asString(""));
    }

    public List<String> listViews(String namespace) {
        return paged(catalogPath() + "/namespaces/" + enc(namespace) + "/views", "identifiers", "vues de " + namespace, id -> id.path("name").asString(""));
    }

    /**
     * La réponse {@code loadTable} (métadonnées comprises), vide si la table n'existe pas. Aucun identifiant
     * vendu. SANS {@code snapshots=refs} : Polaris 1.8.0 répond alors 400 (« Cannot set metadata location with
     * changes to table metadata ») pour toute table qui a des instantanés hors de toute ref — mesuré sur le POC
     * k3d du 2026-10-23 (temperature_quotidienne, 40 instantanés).
     */
    public Optional<JsonNode> loadTable(String namespace, String table) {
        return optional(() -> call("GET", catalogPath() + "/namespaces/" + enc(namespace) + "/tables/" + enc(table), null,
                "table " + namespace + "." + table));
    }

    /** Le {@code metadata-location} courant d'une table (aucun identifiant vendu : pas d'en-tête de délégation). */
    public Optional<String> metadataLocation(String namespace, String table) {
        return loadTable(namespace, table).map(t -> StringUtils.trimToNull(t.path("metadata-location").asString("")));
    }

    /**
     * Supprime la table SANS purge (ADR 0117, #446 : Polaris ne purge plus, graal-api efface les fichiers lui-même) ;
     * absente : rien.
     */
    public void dropTable(String namespace, String table) {
        absentIsFine(() -> call("DELETE", catalogPath() + "/namespaces/" + enc(namespace) + "/tables/" + enc(table)
                + "?purgeRequested=false", null, "suppression de " + namespace + "." + table));
    }

    /** {@code register} (ADR 0084 §5, étape 2) : la table pointe sur ses métadonnées EXISTANTES, rien n'est copié. */
    public void registerTable(String namespace, String table, String metadataLocation, boolean overwrite) {
        ObjectNode body = JSON.createObjectNode();
        body.put("name", table);
        body.put("metadata-location", metadataLocation);
        body.put("overwrite", overwrite);
        call("POST", catalogPath() + "/namespaces/" + enc(namespace) + "/register", body, "enregistrement de " + namespace + "." + table);
    }

    // ── Rôles et principaux (API de gestion) ───────────────────────────────────────────────────

    /** Un droit d'un rôle de catalogue : un privilège sur une ressource ({@code catalog} ou {@code namespace}). */
    public record Grant(String type, List<String> namespace, String privilege) {
        public static Grant onNamespace(String namespace, String privilege) {
            return new Grant("namespace", List.of(namespace), privilege);
        }

        public static Grant onCatalog(String privilege) {
            return new Grant("catalog", List.of(), privilege);
        }
    }

    public List<String> catalogRoles() {
        return names(call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles", null, "rôles de catalogue"), "roles");
    }

    /** Crée le rôle de catalogue ; rend faux s'il existait déjà (409). */
    public boolean createCatalogRole(String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("catalogRole").put("name", role);
        return created(() -> call("POST", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles", body, "création du rôle de catalogue " + role));
    }

    /** Supprime le rôle de catalogue (ses droits partent avec lui) ; un rôle absent n'est pas une erreur. */
    public void deleteCatalogRole(String role) {
        absentIsFine(() -> call("DELETE", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(role), null,
                "suppression du rôle de catalogue " + role));
    }

    /** Les droits d'un rôle de catalogue ; ceux d'un autre type que catalogue/namespace sont rendus tels quels (type, privilège). */
    public List<Grant> grants(String catalogRole) {
        JsonNode r = call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(catalogRole) + "/grants",
                null, "droits du rôle " + catalogRole);
        List<Grant> out = new ArrayList<>();
        for (JsonNode g : r.path("grants")) {
            List<String> ns = new ArrayList<>();
            g.path("namespace").forEach(l -> ns.add(l.asString("")));
            if (g.has("tableName")) {
                ns.add(g.path("tableName").asString(""));
            } else if (g.has("viewName")) {
                ns.add(g.path("viewName").asString(""));
            } else if (g.has("policyName")) {
                ns.add(g.path("policyName").asString(""));
            }
            out.add(new Grant(g.path("type").asString(""), List.copyOf(ns), g.path("privilege").asString("")));
        }
        return out;
    }

    public void addGrant(String catalogRole, Grant grant) {
        call("PUT", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(catalogRole) + "/grants",
                grantBody(grant), "droit " + grant.privilege() + " du rôle " + catalogRole);
    }

    /** Retire un droit ; {@code cascade} : aussi sur les sous-ressources (un droit posé hors de graal sous le namespace). */
    public void revokeGrant(String catalogRole, Grant grant, boolean cascade) {
        call("POST", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(catalogRole) + "/grants?cascade=" + cascade,
                grantBody(grant), "retrait du droit " + grant.privilege() + " du rôle " + catalogRole);
    }

    private static ObjectNode grantBody(Grant grant) {
        ObjectNode body = JSON.createObjectNode();
        ObjectNode g = body.putObject("grant");
        g.put("type", grant.type());
        switch (grant.type()) {
            case "namespace" -> grant.namespace().forEach(g.putArray("namespace")::add);
            case "table", "view" -> {
                List<String> path = grant.namespace();
                path.subList(0, path.size() - 1).forEach(g.putArray("namespace")::add);
                g.put("table".equals(grant.type()) ? "tableName" : "viewName", path.getLast());
            }
            default -> {
            }
        }
        g.put("privilege", grant.privilege());
        return body;
    }

    public List<String> principalRoles() {
        return names(call("GET", "/api/management/v1/principal-roles", null, "rôles de principal"), "roles");
    }

    /** Crée le rôle de principal ; rend faux s'il existait déjà (409). */
    public boolean createPrincipalRole(String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principalRole").put("name", role);
        return created(() -> call("POST", "/api/management/v1/principal-roles", body, "création du rôle de principal " + role));
    }

    /** Supprime le rôle de principal (ses affectations partent avec lui) ; un rôle absent n'est pas une erreur. */
    public void deletePrincipalRole(String role) {
        absentIsFine(() -> call("DELETE", "/api/management/v1/principal-roles/" + enc(role), null, "suppression du rôle de principal " + role));
    }

    /** Les rôles de catalogue que porte un rôle de principal, sur le catalogue de graal. */
    public List<String> catalogRolesOf(String principalRole) {
        return names(call("GET", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()),
                null, "rôles de catalogue de " + principalRole), "roles");
    }

    public void assignCatalogRole(String principalRole, String catalogRole) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("catalogRole").put("name", catalogRole);
        call("PUT", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()), body,
                "rôle de catalogue " + catalogRole + " donné à " + principalRole);
    }

    public void revokeCatalogRole(String principalRole, String catalogRole) {
        call("DELETE", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()) + "/" + enc(catalogRole),
                null, "rôle de catalogue " + catalogRole + " retiré à " + principalRole);
    }

    /** Les principaux qui portent un rôle de principal. */
    public List<String> principalsOf(String principalRole) {
        return names(call("GET", "/api/management/v1/principal-roles/" + enc(principalRole) + "/principals", null, "principaux de " + principalRole), "principals");
    }

    /**
     * Crée le principal ; rend faux s'il existait déjà (409). Polaris rend des identifiants INTERNES à la
     * création : ils ne servent à rien (authentification externe seule, jeton interne refusé) et ne sont
     * ni gardés ni journalisés.
     */
    public boolean createPrincipal(String principal) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principal").put("name", principal);
        return created(() -> call("POST", "/api/management/v1/principals", body, "création du principal " + principal));
    }

    /** Supprime le principal (ses rôles partent avec lui) ; un principal absent n'est pas une erreur. */
    public void deletePrincipal(String principal) {
        try {
            call("DELETE", "/api/management/v1/principals/" + enc(principal), null, "suppression du principal " + principal);
        } catch (PolarisException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
    }

    /** Tous les principaux du realm. */
    public List<String> principals() {
        return names(call("GET", "/api/management/v1/principals", null, "principaux"), "principals");
    }

    public List<String> principalRolesOf(String principal) {
        return names(call("GET", "/api/management/v1/principals/" + enc(principal) + "/principal-roles", null, "rôles de " + principal), "roles");
    }

    public void assignPrincipalRole(String principal, String principalRole) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principalRole").put("name", principalRole);
        call("PUT", "/api/management/v1/principals/" + enc(principal) + "/principal-roles", body, "rôle " + principalRole + " donné à " + principal);
    }

    public void revokePrincipalRole(String principal, String principalRole) {
        call("DELETE", "/api/management/v1/principals/" + enc(principal) + "/principal-roles/" + enc(principalRole), null,
                "rôle " + principalRole + " retiré à " + principal);
    }

    // ── Plomberie ──────────────────────────────────────────────────────────────────────────────

    private static List<String> names(JsonNode response, String field) {
        List<String> out = new ArrayList<>();
        for (JsonNode n : response.path(field)) {
            String name = n.path("name").asString("");
            if (!name.isBlank()) {
                out.add(name);
            }
        }
        return out;
    }

    private List<String> paged(String path, String field, String operation, java.util.function.Function<JsonNode, String> map) {
        List<String> out = new ArrayList<>();
        String page = null;
        String sep = path.contains("?") ? "&" : "?";
        do {
            JsonNode r = call("GET", path + (page == null ? "" : sep + "pageToken=" + enc(page)), null, operation);
            for (JsonNode n : r.path(field)) {
                String v = map.apply(n);
                if (StringUtils.isNotBlank(v)) {
                    out.add(v);
                }
            }
            page = StringUtils.trimToNull(r.path("next-page-token").asString(""));
        } while (page != null);
        return out;
    }

    private static Optional<JsonNode> optional(java.util.function.Supplier<JsonNode> call) {
        try {
            return Optional.of(call.get());
        } catch (PolarisException e) {
            if (e.status() == 404) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private static void absentIsFine(java.util.function.Supplier<JsonNode> call) {
        try {
            call.get();
        } catch (PolarisException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
    }

    private static boolean created(java.util.function.Supplier<JsonNode> call) {
        try {
            call.get();
            return true;
        } catch (PolarisException e) {
            if (e.status() == 409) {
                return false;
            }
            throw e;
        }
    }

    private String bearer() {
        Instant now = Instant.now();
        String t = this.token;
        if (t == null || now.isAfter(this.tokenExpires.minusSeconds(60))) {
            synchronized (this) {
                if (this.token == null || now.isAfter(this.tokenExpires.minusSeconds(60))) {
                    this.token = this.issuer.mintAdmin(now);
                    this.tokenExpires = now.plus(this.issuer.lifetime());
                }
                t = this.token;
            }
        }
        return t;
    }

    JsonNode call(String method, String path, JsonNode body, String operation) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(this.settings.base() + path))
                .timeout(TIMEOUT)
                .header("Authorization", "Bearer " + bearer())
                .header("Polaris-Realm", StringUtils.defaultIfBlank(this.settings.realm(), "POLARIS"))
                .header("Accept", "application/json");
        if (body != null) {
            b.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<String> r;
        try {
            r = this.http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new PolarisException(operation, 503, e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PolarisException(operation, 503, "interrompu");
        }
        if (r.statusCode() / 100 != 2) {
            throw new PolarisException(operation, r.statusCode(), r.body());
        }
        String text = r.body();
        return text == null || text.isBlank() ? JSON.createObjectNode() : JSON.readTree(text);
    }

    static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

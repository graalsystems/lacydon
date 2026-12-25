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
 * The Apache Polaris administration client (ADR 0087): graal-api talks to it as the
 * {@code root} principal (the one the administration tool bootstraps), with a token it signs itself
 * ({@link IcebergOidcIssuer}) — Polaris authentication is EXTERNAL only, no Polaris secret
 * exists. BLOCKING (the JDK's HTTP/1.1): called on an elastic thread.
 *
 * <p>What graal-api does there, and nothing else: the single catalog, one namespace per tenant, the
 * catalog and principal roles that carry the RBAC projection, the principals, and
 * the registration of existing tables ({@code register}, without copying). It neither reads nor writes data.</p>
 */
@Slf4j
public class PolarisClient {

    /** An error returned by Polaris: status and start of the body (never a header or a token). */
    public static final class PolarisException extends RuntimeException {
        private final int status;

        PolarisException(String operation, int status, String body) {
            super("Polaris " + operation + ": HTTP " + status + " " + StringUtils.abbreviate(StringUtils.defaultString(body).replaceAll("\\s+", " "), 300));
            this.status = status;
        }

        public int status() {
            return this.status;
        }
    }

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    /** The separator of namespace levels in the paths of the Iceberg REST catalog. */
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

    /** The catalog (storage profile and properties included, never a key: Polaris stores none), empty if it does not exist. */
    public Optional<JsonNode> loadCatalog() {
        return optional(() -> call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()), null, "catalogue"));
    }

    public JsonNode createCatalog(ObjectNode catalog) {
        ObjectNode body = JSON.createObjectNode();
        body.set("catalog", catalog);
        return call("POST", "/api/management/v1/catalogs", body, "catalog creation");
    }

    /** Rewrites the catalog properties (FULL map), at the version read: 409 if it has moved. */
    public JsonNode updateCatalogProperties(int entityVersion, Map<String, String> properties) {
        ObjectNode body = JSON.createObjectNode();
        body.put("currentEntityVersion", entityVersion);
        ObjectNode p = body.putObject("properties");
        properties.forEach(p::put);
        return call("PUT", "/api/management/v1/catalogs/" + enc(this.settings.catalog()), body, "catalog properties");
    }

    // ── Namespaces (REST catalog API, prefix = catalog name) ───────────────────────────────────

    private String catalogPath() {
        return "/api/catalog/v1/" + enc(this.settings.catalog());
    }

    /** The namespace, empty if it does not exist. */
    public Optional<JsonNode> loadNamespace(String namespace) {
        return optional(() -> call("GET", catalogPath() + "/namespaces/" + enc(namespace), null, "namespace"));
    }

    public JsonNode createNamespace(String namespace, Map<String, String> properties) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("namespace").add(namespace);
        ObjectNode props = body.putObject("properties");
        properties.forEach(props::put);
        return call("POST", catalogPath() + "/namespaces", body, "creation of namespace " + namespace);
    }

    public void updateNamespaceProperties(String namespace, Map<String, String> updates) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("removals");
        ObjectNode u = body.putObject("updates");
        updates.forEach(u::put);
        call("POST", catalogPath() + "/namespaces/" + enc(namespace) + "/properties", body, "properties of namespace " + namespace);
    }

    /** The top-level namespaces of the catalog (paginated). */
    public List<String> listNamespaces() {
        return paged(catalogPath() + "/namespaces", "namespaces", "list of namespaces", ns -> ns.isArray() && ns.size() == 1 ? ns.get(0).asString("") : null);
    }

    /** The direct CHILD namespaces of {@code parent}, levels joined by {@link #NS_SEP}. */
    public List<String> listChildNamespaces(String parent) {
        return paged(catalogPath() + "/namespaces?parent=" + enc(parent), "namespaces", "sub-namespaces of " + parent, ns -> {
            List<String> levels = new ArrayList<>();
            ns.forEach(l -> levels.add(l.asString("")));
            return String.join(NS_SEP, levels);
        });
    }

    public List<String> listTables(String namespace) {
        return paged(catalogPath() + "/namespaces/" + enc(namespace) + "/tables", "identifiers", "tables of " + namespace, id -> id.path("name").asString(""));
    }

    public List<String> listViews(String namespace) {
        return paged(catalogPath() + "/namespaces/" + enc(namespace) + "/views", "identifiers", "views of " + namespace, id -> id.path("name").asString(""));
    }

    /**
     * The {@code loadTable} response (metadata included), empty if the table does not exist. No vended
     * credential. WITHOUT {@code snapshots=refs}: Polaris 1.8.0 then answers 400 ("Cannot set metadata location with
     * changes to table metadata") for every table that has snapshots outside any ref — measured on the k3d
     * POC of 2026-10-23 (temperature_quotidienne, 40 snapshots).
     */
    public Optional<JsonNode> loadTable(String namespace, String table) {
        return optional(() -> call("GET", catalogPath() + "/namespaces/" + enc(namespace) + "/tables/" + enc(table), null,
                "table " + namespace + "." + table));
    }

    /** The current {@code metadata-location} of a table (no vended credential: no delegation header). */
    public Optional<String> metadataLocation(String namespace, String table) {
        return loadTable(namespace, table).map(t -> StringUtils.trimToNull(t.path("metadata-location").asString("")));
    }

    /**
     * Drops the table WITHOUT purge (ADR 0117, #446: Polaris no longer purges, graal-api erases the files itself);
     * absent: nothing.
     */
    public void dropTable(String namespace, String table) {
        absentIsFine(() -> call("DELETE", catalogPath() + "/namespaces/" + enc(namespace) + "/tables/" + enc(table)
                + "?purgeRequested=false", null, "deletion of " + namespace + "." + table));
    }

    /** Drops the view; absent: nothing. */
    public void dropView(String namespace, String view) {
        absentIsFine(() -> call("DELETE", catalogPath() + "/namespaces/" + enc(namespace) + "/views/" + enc(view), null,
                "deletion of view " + namespace + "." + view));
    }

    /** Drops an EMPTY namespace (Polaris refuses one that holds anything); absent: nothing. */
    public void dropNamespace(String namespace) {
        absentIsFine(() -> call("DELETE", catalogPath() + "/namespaces/" + enc(namespace), null, "deletion of namespace " + namespace));
    }

    /** {@code register} (ADR 0084 §5, step 2): the table points to its EXISTING metadata, nothing is copied. */
    public void registerTable(String namespace, String table, String metadataLocation, boolean overwrite) {
        ObjectNode body = JSON.createObjectNode();
        body.put("name", table);
        body.put("metadata-location", metadataLocation);
        body.put("overwrite", overwrite);
        call("POST", catalogPath() + "/namespaces/" + enc(namespace) + "/register", body, "registration of " + namespace + "." + table);
    }

    // ── Roles and principals (management API) ──────────────────────────────────────────────────

    /** A permission of a catalog role: a privilege on a resource ({@code catalog} or {@code namespace}). */
    public record Grant(String type, List<String> namespace, String privilege) {
        public static Grant onNamespace(String namespace, String privilege) {
            return new Grant("namespace", List.of(namespace), privilege);
        }

        public static Grant onCatalog(String privilege) {
            return new Grant("catalog", List.of(), privilege);
        }
    }

    public List<String> catalogRoles() {
        return names(call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles", null, "catalog roles"), "roles");
    }

    /** Creates the catalog role; returns false if it already existed (409). */
    public boolean createCatalogRole(String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("catalogRole").put("name", role);
        return created(() -> call("POST", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles", body, "creation of catalog role " + role));
    }

    /** Deletes the catalog role (its permissions go with it); a missing role is not an error. */
    public void deleteCatalogRole(String role) {
        absentIsFine(() -> call("DELETE", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(role), null,
                "deletion of catalog role " + role));
    }

    /** The permissions of a catalog role; those of a type other than catalog/namespace are returned as is (type, privilege). */
    public List<Grant> grants(String catalogRole) {
        JsonNode r = call("GET", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(catalogRole) + "/grants",
                null, "permissions of role " + catalogRole);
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
                grantBody(grant), "permission " + grant.privilege() + " of role " + catalogRole);
    }

    /** Removes a permission; {@code cascade}: also on subresources (a permission set outside graal under the namespace). */
    public void revokeGrant(String catalogRole, Grant grant, boolean cascade) {
        call("POST", "/api/management/v1/catalogs/" + enc(this.settings.catalog()) + "/catalog-roles/" + enc(catalogRole) + "/grants?cascade=" + cascade,
                grantBody(grant), "removal of permission " + grant.privilege() + " from role " + catalogRole);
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
        return names(call("GET", "/api/management/v1/principal-roles", null, "principal roles"), "roles");
    }

    /** Creates the principal role; returns false if it already existed (409). */
    public boolean createPrincipalRole(String role) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principalRole").put("name", role);
        return created(() -> call("POST", "/api/management/v1/principal-roles", body, "creation of principal role " + role));
    }

    /** Deletes the principal role (its assignments go with it); a missing role is not an error. */
    public void deletePrincipalRole(String role) {
        absentIsFine(() -> call("DELETE", "/api/management/v1/principal-roles/" + enc(role), null, "deletion of principal role " + role));
    }

    /** The catalog roles that a principal role carries, on graal's catalog. */
    public List<String> catalogRolesOf(String principalRole) {
        return names(call("GET", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()),
                null, "catalog roles of " + principalRole), "roles");
    }

    public void assignCatalogRole(String principalRole, String catalogRole) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("catalogRole").put("name", catalogRole);
        call("PUT", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()), body,
                "catalog role " + catalogRole + " granted to " + principalRole);
    }

    public void revokeCatalogRole(String principalRole, String catalogRole) {
        call("DELETE", "/api/management/v1/principal-roles/" + enc(principalRole) + "/catalog-roles/" + enc(this.settings.catalog()) + "/" + enc(catalogRole),
                null, "catalog role " + catalogRole + " removed from " + principalRole);
    }

    /** The principals that carry a principal role. */
    public List<String> principalsOf(String principalRole) {
        return names(call("GET", "/api/management/v1/principal-roles/" + enc(principalRole) + "/principals", null, "principals of " + principalRole), "principals");
    }

    /**
     * Creates the principal; returns false if it already existed (409). Polaris returns INTERNAL credentials at
     * creation: they are of no use (external authentication only, internal token refused) and are
     * neither kept nor logged.
     */
    public boolean createPrincipal(String principal) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principal").put("name", principal);
        return created(() -> call("POST", "/api/management/v1/principals", body, "creation of principal " + principal));
    }

    /** Deletes the principal (its roles go with it); a missing principal is not an error. */
    public void deletePrincipal(String principal) {
        try {
            call("DELETE", "/api/management/v1/principals/" + enc(principal), null, "deletion of principal " + principal);
        } catch (PolarisException e) {
            if (e.status() != 404) {
                throw e;
            }
        }
    }

    /** All the principals of the realm. */
    public List<String> principals() {
        return names(call("GET", "/api/management/v1/principals", null, "principals"), "principals");
    }

    public List<String> principalRolesOf(String principal) {
        return names(call("GET", "/api/management/v1/principals/" + enc(principal) + "/principal-roles", null, "roles of " + principal), "roles");
    }

    public void assignPrincipalRole(String principal, String principalRole) {
        ObjectNode body = JSON.createObjectNode();
        body.putObject("principalRole").put("name", principalRole);
        call("PUT", "/api/management/v1/principals/" + enc(principal) + "/principal-roles", body, "role " + principalRole + " granted to " + principal);
    }

    public void revokePrincipalRole(String principal, String principalRole) {
        call("DELETE", "/api/management/v1/principals/" + enc(principal) + "/principal-roles/" + enc(principalRole), null,
                "role " + principalRole + " removed from " + principal);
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
            throw new PolarisException(operation, 503, "interrupted");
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

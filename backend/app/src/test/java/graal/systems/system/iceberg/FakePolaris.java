package graal.systems.system.iceberg;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Un Polaris EN MÉMOIRE, au protocole de la 1.8.0 (API de gestion et catalogue REST, chemins et corps relus
 * dans spec/polaris-management-service.yml de l'amont, et mesurés le 2026-10-23 par
 * dev/k3d/catalogue-alternatives/sonde.sh) : ce que {@link PolarisClient} appelle, et rien d'autre. Chaque
 * appel doit porter un jeton de l'émetteur de graal-api au {@code sub} {@code root}, avec
 * {@code PRINCIPAL_ROLE:ALL}, et l'en-tête {@code Polaris-Realm} (sinon 401) — comme le vrai, en
 * authentification externe seule.
 */
final class FakePolaris implements AutoCloseable {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String M = "/api/management/v1";
    static final String C = "/api/catalog/v1/graal";

    final HttpServer server;
    final IcebergOidcIssuer issuer;
    /** Le catalogue (corps de création, plus entityVersion), {@code null} tant qu'il n'existe pas. */
    ObjectNode catalog;
    /** rôle de catalogue → droits « type|chemin|privilège ». */
    final Map<String, Set<String>> catalogRoles = new LinkedHashMap<>();
    /** rôle de principal → rôles de catalogue qu'il porte. */
    final Map<String, Set<String>> principalRoles = new LinkedHashMap<>();
    /** principal → rôles de principal. */
    final Map<String, Set<String>> principals = new LinkedHashMap<>();
    /** namespace (niveaux séparés par \u001F) → corps (namespace, propriétés). */
    final Map<String, ObjectNode> namespaces = new LinkedHashMap<>();
    /** « ns.table » → metadata-location. */
    final Map<String, String> tables = new LinkedHashMap<>();
    final List<String> calls = new CopyOnWriteArrayList<>();

    FakePolaris(IcebergOidcIssuer issuer) throws IOException {
        this.issuer = issuer;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/", this::handle);
        this.server.start();
    }

    String url() {
        return "http://127.0.0.1:" + this.server.getAddress().getPort();
    }

    @Override
    public void close() {
        this.server.stop(0);
    }

    static String grant(String type, String path, String privilege) {
        return type + "|" + path + "|" + privilege;
    }

    private void handle(HttpExchange ex) throws IOException {
        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        String query = ex.getRequestURI().getRawQuery();
        this.calls.add(method + " " + path + (query == null ? "" : "?" + query));
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        boolean ok = auth != null && auth.startsWith("Bearer ") && "POLARIS".equals(ex.getRequestHeaders().getFirst("Polaris-Realm"))
                && this.issuer.verify(auth.substring(7), Instant.now()).map(c -> {
                    try {
                        return "root".equals(c.getSubject()) && c.getStringListClaim("roles").contains("PRINCIPAL_ROLE:ALL");
                    } catch (java.text.ParseException e) {
                        return false;
                    }
                }).orElse(false);
        if (!ok) {
            send(ex, 401, JSON.createObjectNode().put("error", "unauthorized"));
            return;
        }
        byte[] in = ex.getRequestBody().readAllBytes();
        JsonNode body = in.length == 0 ? null : JSON.readTree(in);
        try {
            if (path.startsWith(C + "/namespaces")) {
                catalogApi(ex, method, path.substring(C.length()).split("/"), body, query);
            } else if (path.startsWith(M + "/")) {
                management(ex, method, path.substring(M.length() + 1).split("/"), body);
            } else {
                send(ex, 404, JSON.createObjectNode().put("error", "not found " + path));
            }
        } catch (RuntimeException e) {
            send(ex, 500, JSON.createObjectNode().put("error", e.toString()));
        }
    }

    private static String dec(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }

    private void management(HttpExchange ex, String method, String[] seg, JsonNode body) throws IOException {
        switch (seg[0]) {
            case "catalogs" -> catalogs(ex, method, seg, body);
            case "principal-roles" -> principalRoles(ex, method, seg, body);
            case "principals" -> principals(ex, method, seg, body);
            default -> send(ex, 404, JSON.createObjectNode().put("error", "not found"));
        }
    }

    private void catalogs(HttpExchange ex, String method, String[] seg, JsonNode body) throws IOException {
        if (seg.length == 1 && method.equals("POST")) {
            if (this.catalog != null) {
                send(ex, 409, JSON.createObjectNode().put("error", "exists"));
                return;
            }
            this.catalog = (ObjectNode) body.path("catalog").deepCopy();
            this.catalog.put("entityVersion", 1);
            this.catalogRoles.put("catalog_admin", new LinkedHashSet<>(List.of(grant("catalog", "", "CATALOG_MANAGE_ACCESS"))));
            send(ex, 201, this.catalog);
        } else if (this.catalog == null) {
            send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
        } else if (seg.length == 2 && method.equals("PUT")) {
            if (body.path("currentEntityVersion").asInt() != this.catalog.path("entityVersion").asInt()) {
                send(ex, 409, JSON.createObjectNode().put("error", "version"));
                return;
            }
            this.catalog.set("properties", body.path("properties").deepCopy());
            this.catalog.put("entityVersion", this.catalog.path("entityVersion").asInt() + 1);
            send(ex, 200, this.catalog);
        } else if (seg.length == 2) {
            send(ex, 200, this.catalog);
        } else if (seg.length == 3 && method.equals("POST")) {
            String name = body.path("catalogRole").path("name").asString("");
            if (this.catalogRoles.putIfAbsent(name, new LinkedHashSet<>()) != null) {
                send(ex, 409, JSON.createObjectNode().put("error", "exists"));
                return;
            }
            send(ex, 201, JSON.createObjectNode().put("name", name));
        } else if (seg.length == 3) {
            send(ex, 200, names("roles", this.catalogRoles.keySet()));
        } else if (seg.length == 4 && method.equals("DELETE")) {
            // DELETE catalogs/graal/catalog-roles/{r} : le rôle et ses droits partent, et il quitte les rôles de principal.
            String role = dec(seg[3]);
            if (this.catalogRoles.remove(role) == null) {
                send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
                return;
            }
            this.principalRoles.values().forEach(carried -> carried.remove(role));
            send(ex, 204, null);
        } else {
            grants(ex, method, this.catalogRoles.get(dec(seg[3])), body);
        }
    }

    /** {@code catalogs/graal/catalog-roles/{r}/grants} : GET liste, PUT ajoute, POST retire. */
    private void grants(HttpExchange ex, String method, Set<String> g, JsonNode body) throws IOException {
        if (g == null) {
            send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
            return;
        }
        if (method.equals("GET")) {
            ObjectNode r = JSON.createObjectNode();
            ArrayNode a = r.putArray("grants");
            for (String x : g) {
                String[] p = x.split("\\|", -1);
                ObjectNode o = a.addObject().put("type", p[0]).put("privilege", p[2]);
                String[] levels = p[1].isEmpty() ? new String[0] : p[1].split("\\.");
                if (p[0].equals("namespace")) {
                    ArrayNode ns = o.putArray("namespace");
                    for (String l : levels) {
                        ns.add(l);
                    }
                } else if (p[0].equals("table")) {
                    ArrayNode ns = o.putArray("namespace");
                    for (int i = 0; i < levels.length - 1; i++) {
                        ns.add(levels[i]);
                    }
                    o.put("tableName", levels[levels.length - 1]);
                }
            }
            send(ex, 200, r);
            return;
        }
        JsonNode gr = body.path("grant");
        List<String> levels = new ArrayList<>();
        gr.path("namespace").forEach(l -> levels.add(l.asString("")));
        if (gr.has("tableName")) {
            levels.add(gr.path("tableName").asString(""));
        }
        String key = grant(gr.path("type").asString(""), String.join(".", levels), gr.path("privilege").asString(""));
        if (method.equals("PUT")) {
            g.add(key);
        } else {
            g.remove(key);
        }
        send(ex, 201, null);
    }

    private void principalRoles(HttpExchange ex, String method, String[] seg, JsonNode body) throws IOException {
        if (seg.length == 1 && method.equals("POST")) {
            String name = body.path("principalRole").path("name").asString("");
            if (this.principalRoles.putIfAbsent(name, new LinkedHashSet<>()) != null) {
                send(ex, 409, JSON.createObjectNode().put("error", "exists"));
                return;
            }
            send(ex, 201, JSON.createObjectNode().put("name", name));
            return;
        }
        if (seg.length == 1) {
            send(ex, 200, names("roles", this.principalRoles.keySet()));
            return;
        }
        String pr = dec(seg[1]);
        Set<String> carried = this.principalRoles.get(pr);
        if (carried == null) {
            send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
        } else if (seg.length == 2 && method.equals("DELETE")) {
            // DELETE principal-roles/{r} : le rôle part, et ses principaux le perdent.
            this.principalRoles.remove(pr);
            this.principals.values().forEach(roles -> roles.remove(pr));
            send(ex, 204, null);
        } else if (seg[2].equals("principals")) {
            send(ex, 200, names("principals", this.principals.entrySet().stream().filter(e -> e.getValue().contains(pr)).map(Map.Entry::getKey).toList()));
        } else if (seg.length == 4 && method.equals("PUT")) {
            carried.add(body.path("catalogRole").path("name").asString(""));
            send(ex, 201, null);
        } else if (seg.length == 4) {
            send(ex, 200, names("roles", carried));
        } else {
            carried.remove(dec(seg[4]));
            send(ex, 204, null);
        }
    }

    private void principals(HttpExchange ex, String method, String[] seg, JsonNode body) throws IOException {
        if (seg.length == 1 && method.equals("GET")) {
            send(ex, 200, names("principals", this.principals.keySet()));
            return;
        }
        if (seg.length == 1) {
            String name = body.path("principal").path("name").asString("");
            if (this.principals.putIfAbsent(name, new LinkedHashSet<>()) != null) {
                send(ex, 409, JSON.createObjectNode().put("error", "exists"));
                return;
            }
            ObjectNode r = JSON.createObjectNode();
            r.putObject("principal").put("name", name);
            r.putObject("credentials").put("clientId", "id").put("clientSecret", "inutilise");
            send(ex, 201, r);
            return;
        }
        Set<String> roles = this.principals.get(dec(seg[1]));
        if (roles == null) {
            send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
        } else if (seg.length == 2 && method.equals("DELETE")) {
            this.principals.remove(dec(seg[1]));
            send(ex, 204, null);
        } else if (seg.length == 4) {
            roles.remove(dec(seg[3]));
            send(ex, 204, null);
        } else if (method.equals("PUT")) {
            String pr = body.path("principalRole").path("name").asString("");
            if (!this.principalRoles.containsKey(pr)) {
                send(ex, 404, JSON.createObjectNode().put("error", "NotFound"));
                return;
            }
            roles.add(pr);
            send(ex, 201, null);
        } else {
            send(ex, 200, names("roles", roles));
        }
    }

    private static ObjectNode names(String field, java.util.Collection<String> names) {
        ObjectNode r = JSON.createObjectNode();
        ArrayNode a = r.putArray(field);
        names.forEach(n -> a.addObject().put("name", n));
        return r;
    }

    /** L'emplacement que Polaris CALCULE pour un namespace : la base du catalogue, puis ses niveaux. */
    private String locationOf(String ns) {
        String base = this.catalog.path("properties").path("default-base-location").asString("");
        return base + ns.replace("\u001F", "/") + "/";
    }

    /** Un namespace tel que le rendrait Polaris (emplacement calculé), pour amorcer un test. */
    ObjectNode putNamespace(String name, Map<String, String> properties) {
        ObjectNode ns = JSON.createObjectNode();
        for (String l : name.split("\u001F")) {
            ns.withArray("namespace").add(l);
        }
        ObjectNode props = ns.putObject("properties");
        properties.forEach(props::put);
        props.put("location", locationOf(name));
        this.namespaces.put(name, ns);
        return ns;
    }

    private void catalogApi(HttpExchange ex, String method, String[] seg, JsonNode body, String query) throws IOException {
        // /namespaces[?parent=][/{ns}[/properties|/tables[/{t}]|/views|/register]]
        if (seg.length == 2) {
            if (method.equals("GET")) {
                String parent = query != null && query.startsWith("parent=") ? dec(query.substring(7).split("&")[0]) : null;
                ObjectNode r = JSON.createObjectNode();
                ArrayNode a = r.putArray("namespaces");
                this.namespaces.keySet().stream().filter(n -> parent == null ? !n.contains("\u001F")
                                : n.startsWith(parent + "\u001F") && !n.substring(parent.length() + 1).contains("\u001F"))
                        .forEach(n -> {
                            ArrayNode levels = a.addArray();
                            for (String l : n.split("\u001F")) {
                                levels.add(l);
                            }
                        });
                send(ex, 200, r);
                return;
            }
            List<String> levels = new ArrayList<>();
            body.path("namespace").forEach(l -> levels.add(l.asString("")));
            String name = String.join("\u001F", levels);
            if (this.namespaces.containsKey(name)) {
                send(ex, 409, JSON.createObjectNode().put("error", "exists"));
                return;
            }
            if (body.path("properties").has("location")) {
                send(ex, 400, JSON.createObjectNode().put("error", "custom location, which is not enabled"));
                return;
            }
            Map<String, String> props = new LinkedHashMap<>();
            body.path("properties").properties().forEach(e -> props.put(e.getKey(), e.getValue().asString("")));
            send(ex, 200, putNamespace(name, props));
            return;
        }
        String ns = dec(seg[2]);
        ObjectNode n = this.namespaces.get(ns);
        if (n == null) {
            send(ex, 404, JSON.createObjectNode().put("error", "NoSuchNamespace"));
            return;
        }
        if (seg.length == 3) {
            send(ex, 200, n);
        } else if (seg[3].equals("properties")) {
            body.path("updates").properties().forEach(e -> ((ObjectNode) n.path("properties")).put(e.getKey(), e.getValue().asString("")));
            send(ex, 200, JSON.createObjectNode());
        } else if (seg[3].equals("register")) {
            String key = ns + "." + body.path("name").asString("");
            if (this.tables.containsKey(key) && !body.path("overwrite").asBoolean(false)) {
                send(ex, 409, JSON.createObjectNode().put("error", "AlreadyExists"));
                return;
            }
            this.tables.put(key, body.path("metadata-location").asString(""));
            send(ex, 200, JSON.createObjectNode().put("metadata-location", this.tables.get(key)));
        } else if (seg[3].equals("views")) {
            send(ex, 200, JSON.createObjectNode().set("identifiers", JSON.createArrayNode()));
        } else if (seg[3].equals("tables") && seg.length == 4) {
            ObjectNode r = JSON.createObjectNode();
            ArrayNode ids = r.putArray("identifiers");
            this.tables.keySet().stream().filter(k -> k.startsWith(ns + ".")).forEach(k -> {
                ObjectNode id = ids.addObject();
                id.putArray("namespace").add(ns);
                id.put("name", k.substring(ns.length() + 1));
            });
            send(ex, 200, r);
        } else {
            if (query != null && query.contains("snapshots=refs")) {
                // Polaris 1.8.0, mesuré : 400 sur une table à instantanés hors de toute ref (POC k3d, D1).
                send(ex, 400, JSON.createObjectNode().put("error", "Cannot set metadata location with changes to table metadata"));
                return;
            }
            String table = dec(seg[4]);
            String loc = this.tables.get(ns + "." + table);
            if (loc == null) {
                send(ex, 404, JSON.createObjectNode().put("error", "NoSuchTable"));
                return;
            }
            ObjectNode r = JSON.createObjectNode().put("metadata-location", loc);
            ObjectNode m = r.putObject("metadata");
            m.put("table-uuid", UUID.nameUUIDFromBytes((ns + "." + table).getBytes(StandardCharsets.UTF_8)).toString());
            m.put("location", "s3://graal-iceberg/" + ns + "/x").put("current-schema-id", 0).put("current-snapshot-id", 7);
            ObjectNode schema = m.putArray("schemas").addObject().put("type", "struct").put("schema-id", 0);
            schema.putArray("fields").addObject().put("id", 1).put("name", "jour").put("required", true).put("type", "date");
            m.putArray("snapshots").addObject().put("snapshot-id", 7).put("timestamp-ms", 1_760_000_000_000L);
            send(ex, 200, r);
        }
    }

    private static void send(HttpExchange ex, int status, JsonNode body) throws IOException {
        byte[] out = body == null ? new byte[0] : JSON.writeValueAsBytes(body);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
            ex.getResponseBody().write(out);
        }
        ex.close();
    }
}

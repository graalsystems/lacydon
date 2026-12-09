package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La couche de gouvernance du catalogue dans le VRAI contexte (2026-10-19) : routes, droits, contrat.
 *
 * <ul>
 *   <li>gouvernance d'une table et d'une colonne par PATCH : propriétaire, stewards, tags normalisés,
 *       certification dont l'auteur et la date viennent du serveur, termes de glossaire, classification ;
 *       la référence moteur ne se patche pas ; valeurs hors liste refusées (400) ;</li>
 *   <li>glossaire : création, doublon 409, recherche, PATCH, actifs filtrés par couche, suppression ;</li>
 *   <li>recherche : un lecteur d'UNE couche reçoit sa limite pleine de tables lisibles ; facettes ;</li>
 *   <li>synchronisation sans catalogue Iceberg (le harnais n'en a pas) : 501 feature_disabled, état
 *       {@code disabled} ; couche non synchronisée 400 ; sous-ressources d'une table sans moteur 400 ;
 *       usages 501 ;</li>
 *   <li>une lecture n'écrit plus : {@code GET /layers/default} absente → 404, rien créé ;</li>
 *   <li>refus : carole (aucune affectation) 403 partout ; un autre locataire ne voit rien.</li>
 * </ul>
 */
class CatalogGovernanceContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TABLE_JSON = "application/vnd.graal.systems.v1.table+json";
    static final String FIELD_JSON = "application/vnd.graal.systems.v1.field+json";
    static final String PATCH_JSON = "application/json-patch+json;charset=UTF-8";

    private final ObjectMapper json = new ObjectMapper();
    private String suffix;
    private String l1;
    private String l2;

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    /** Dora : Catalog Reader sur la couche l1 SEULEMENT. */
    private static String dora() {
        return FullContext.userToken(FullContext.REALM_A, "sub-gov-dora");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String contentType, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", TENANT_A).accept(MediaType.ALL);
        if (body != null) {
            return spec.contentType(MediaType.parseMediaType(contentType)).bodyValue(body).exchange().expectBody(String.class).returnResult();
        }
        return spec.exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String uri, String token) {
        return call(HttpMethod.GET, uri, token, null, null);
    }

    private JsonNode body(EntityExchangeResult<String> r) {
        return this.json.readTree(r.getResponseBody() == null ? "null" : r.getResponseBody());
    }

    private static int status(EntityExchangeResult<String> r) {
        return r.getStatus().value();
    }

    private String create(String uri, String contentType, String body) {
        EntityExchangeResult<String> r = call(HttpMethod.POST, uri, alice(), contentType, body);
        assertThat(status(r)).as(uri + " " + r.getResponseBody()).isEqualTo(201);
        return body(r).get("id").asString();
    }

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.suffix = UUID.randomUUID().toString().substring(0, 8);
        FullContext.sql("insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                // nom et courriel PROPRES à ce test : « dora » existe déjà (DirectoryReadContextTest, LowCodeGalleryContextTest),
                // et un conflit sur l'un d'eux faisait sauter l'insertion en silence (mesuré au verify complet de 57408a61 : « Can not find remote user sub-gov-dora », GET /tables en 400)
                + "('gov-user-dora', '" + TENANT_A + "', 'sub-gov-dora', 'gov-dora', '***************', 'gov-dora@graal.test', false, now(), now()) "
                + "on conflict (id) do update set remote_user_id = excluded.remote_user_id, tenant_id = excluded.tenant_id");
        this.l1 = create("/layers", "application/vnd.graal.systems.v1.layer+json",
                "{\"name\":\"gov-l1-" + this.suffix + "\",\"technical_name\":\"gov-l1-" + this.suffix + "\",\"description\":\"l1\"}");
        this.l2 = create("/layers", "application/vnd.graal.systems.v1.layer+json",
                "{\"name\":\"gov-l2-" + this.suffix + "\",\"technical_name\":\"gov-l2-" + this.suffix + "\",\"description\":\"l2\"}");
        FullContext.sql("insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                + "('gov-ra-dora-" + this.suffix + "', '" + TENANT_A + "', '0000-0000-0000-0049', 'gov-user-dora', 'user', '" + this.l1 + "', 'catalog', now(), now())");
    }

    @AfterEach
    void clean() {
        FullContext.sql("delete from s_meta.layer where technical_name like 'gov-%'",
                "delete from s_meta.glossary_term where tenant_id = '" + TENANT_A + "' and name like 'gov-%'",
                "delete from s_iam.role_assignment where principal_id = 'gov-user-dora' or resource_id in ('" + this.l1 + "', '" + this.l2 + "')");
    }

    private String database(String layer, String name) {
        return create("/layers/" + layer + "/databases", "application/vnd.graal.systems.v1.database+json",
                "{\"name\":\"" + name + "\",\"technical_name\":\"" + name + "\"}");
    }

    private String table(String layer, String database, String name) {
        return create("/layers/" + layer + "/databases/" + database + "/tables", TABLE_JSON,
                "{\"name\":\"" + name + "\",\"technical_name\":\"" + name + "\",\"type\":\"dataset\",\"uri\":\"s3://b/" + name + "\",\"format\":\"parquet\"}");
    }

    @Test
    @DisplayName("gouvernance d'une table et d'une colonne : propriétaire, tags, certification (auteur et date du serveur), termes, classification")
    void governanceByPatch() {
        String db = database(this.l1, "gov-db-" + this.suffix);
        String table = table(this.l1, db, "gov-clients");
        String base = "/layers/" + this.l1 + "/databases/" + db + "/tables/" + table;
        String term = create("/glossary/terms", "application/vnd.graal.systems.v1.glossaryterm+json",
                "{\"name\":\"gov-Client-" + this.suffix + "\",\"description\":\"une personne qui achète\",\"synonyms\":[\"acheteur\",\" acheteur \"]}");

        EntityExchangeResult<String> patched = call(HttpMethod.PATCH, base, alice(), PATCH_JSON, """
                [{"op":"add","path":"/owner","value":{"type":"group","id":"g-finance"}},
                 {"op":"add","path":"/stewards","value":[{"type":"user","id":"c7-user-a"}]},
                 {"op":"add","path":"/tags","value":["PII"," Gold ","pii"]},
                 {"op":"add","path":"/certification","value":{"status":"certified","note":"revue","by":"usurpateur","at":"2000-01-01T00:00:00Z"}},
                 {"op":"add","path":"/glossary_terms","value":[{"id":"%s"}]},
                 {"op":"add","path":"/engine","value":{"catalog":"iceberg","namespace":"t_autre","name":"secret"}},
                 {"op":"add","path":"/qualified_name","value":"iceberg.t_autre.secret"}]""".formatted(term));
        assertThat(status(patched)).as(patched.getResponseBody()).isEqualTo(200);
        JsonNode t = body(get(base, alice()));
        assertThat(t.get("owner").get("type").asString()).isEqualTo("group");
        assertThat(t.get("stewards").get(0).get("id").asString()).isEqualTo("c7-user-a");
        assertThat(t.get("tags").get(0).asString()).isEqualTo("gold");
        assertThat(t.get("tags").get(1).asString()).isEqualTo("pii");
        assertThat(t.get("tags").size()).isEqualTo(2);
        assertThat(t.get("certification").get("status").asString()).isEqualTo("certified");
        assertThat(t.get("certification").get("by").asString()).as("l'auteur vient du jeton").isEqualTo("c7-user-a");
        assertThat(t.get("certification").get("at").asString()).doesNotStartWith("2000");
        assertThat(t.get("glossary_terms").get(0).get("name").asString()).isEqualTo("gov-Client-" + this.suffix);
        assertThat(t.has("engine")).as("la référence moteur ne se patche pas").isFalse();
        assertThat(t.has("qualified_name")).isFalse();
        assertThat(t.get("status").asString()).isEqualTo("active");

        // champs refusés : 400 nommé
        EntityExchangeResult<String> badTag = call(HttpMethod.PATCH, base, alice(), PATCH_JSON, "[{\"op\":\"add\",\"path\":\"/tags\",\"value\":[\"pas un tag !\"]}]");
        assertThat(status(badTag)).isEqualTo(400);
        assertThat(body(badTag).get("code").asString()).isEqualTo("INVALID_GOVERNANCE");
        assertThat(status(call(HttpMethod.PATCH, base, alice(), PATCH_JSON,
                "[{\"op\":\"add\",\"path\":\"/glossary_terms\",\"value\":[{\"id\":\"inconnu\"}]}]"))).isEqualTo(400);
        assertThat(status(call(HttpMethod.PATCH, base, alice(), PATCH_JSON,
                "[{\"op\":\"add\",\"path\":\"/owner\",\"value\":{\"type\":\"robot\",\"id\":\"x\"}}]"))).isEqualTo(400);

        // une colonne : classification (liste fermée), tags, terme, description
        String field = create(base + "/fields", FIELD_JSON, "{\"name\":\"email\",\"technical_name\":\"email\",\"type\":\"string\",\"nullable\":true}");
        EntityExchangeResult<String> classified = call(HttpMethod.PATCH, base + "/fields/" + field, alice(), PATCH_JSON, """
                [{"op":"add","path":"/classification","value":"PII"},{"op":"add","path":"/tags","value":["contact"]},
                 {"op":"add","path":"/glossary_terms","value":[{"id":"%s"}]},{"op":"replace","path":"/description","value":"courriel"}]""".formatted(term));
        assertThat(status(classified)).as(classified.getResponseBody()).isEqualTo(200);
        JsonNode f = body(get(base + "/fields/" + field, alice()));
        assertThat(f.get("classification").asString()).isEqualTo("pii");
        assertThat(f.get("description").asString()).isEqualTo("courriel");
        assertThat(f.get("tags").get(0).asString()).isEqualTo("contact");
        EntityExchangeResult<String> badClass = call(HttpMethod.PATCH, base + "/fields/" + field, alice(), PATCH_JSON,
                "[{\"op\":\"add\",\"path\":\"/classification\",\"value\":\"secret-defense\"}]");
        assertThat(status(badClass)).isEqualTo(400);

        // les actifs du terme : la table et la colonne
        JsonNode assets = body(get("/glossary/terms/" + term + "/assets", alice()));
        assertThat(assets.findValuesAsString("kind")).containsExactlyInAnyOrder("table", "field");
        // la recherche trouve la table par son terme et par son tag ; facettes
        assertThat(body(get("/tables?search=" + "gov-Client", alice())).findValuesAsString("table")).contains("gov-clients");
        JsonNode facets = body(get("/tables/facets?tag=pii&layer=gov-l1-" + this.suffix, alice()));
        assertThat(facets.get("total").asLong()).isEqualTo(1);
        assertThat(facets.get("facets").get("certification").get(0).get("value").asString()).isEqualTo("certified");
        assertThat(facets.get("facets").get("classification").get(0).get("value").asString()).isEqualTo("pii");

        // carole : aucune lecture, aucune écriture
        assertThat(status(call(HttpMethod.PATCH, base, carole(), PATCH_JSON, "[{\"op\":\"add\",\"path\":\"/tags\",\"value\":[\"x\"]}]"))).isEqualTo(403);
        assertThat(body(get("/tables/facets", carole())).get("total").asLong()).isZero();
    }

    @Test
    @DisplayName("glossaire : création, doublon 409, recherche, PATCH, suppression ; carole 403 ; un autre locataire ne voit rien")
    void glossary() {
        String name = "gov-Marge-" + this.suffix;
        String term = create("/glossary/terms", "application/vnd.graal.systems.v1.glossaryterm+json",
                "{\"name\":\"" + name + "\",\"owner\":{\"type\":\"user\",\"id\":\"c7-user-a\"}}");
        EntityExchangeResult<String> duplicate = call(HttpMethod.POST, "/glossary/terms", alice(), "application/vnd.graal.systems.v1.glossaryterm+json",
                "{\"name\":\"" + name.toUpperCase() + "\"}");
        assertThat(status(duplicate)).isEqualTo(409);
        assertThat(body(duplicate).get("code").asString()).isEqualTo("GLOSSARY_TERM_ALREADY_EXISTS");
        JsonNode searched = body(get("/glossary/terms?search=marge-" + this.suffix, alice()));
        assertThat(searched.size()).isEqualTo(1);
        assertThat(searched.get(0).get("id").asString()).isEqualTo(term);
        assertThat(searched.get(0).get("owner").get("id").asString()).isEqualTo("c7-user-a");
        EntityExchangeResult<String> renamed = call(HttpMethod.PATCH, "/glossary/terms/" + term, alice(), PATCH_JSON,
                "[{\"op\":\"replace\",\"path\":\"/name\",\"value\":\"gov-Marge brute-" + this.suffix + "\"},{\"op\":\"replace\",\"path\":\"/id\",\"value\":\"autre\"}]");
        assertThat(status(renamed)).as(renamed.getResponseBody()).isEqualTo(200);
        assertThat(body(renamed).get("id").asString()).as("l'identifiant ne se patche pas").isEqualTo(term);
        assertThat(body(get("/glossary/terms/" + term, alice())).get("name").asString()).isEqualTo("gov-Marge brute-" + this.suffix);

        assertThat(status(get("/glossary/terms", carole()))).isEqualTo(403);
        assertThat(status(get("/glossary/terms/" + term, carole()))).isEqualTo(403);
        assertThat(status(call(HttpMethod.POST, "/glossary/terms", carole(), "application/vnd.graal.systems.v1.glossaryterm+json", "{\"name\":\"gov-x\"}")))
                .isEqualTo(403);
        assertThat(status(call(HttpMethod.DELETE, "/glossary/terms/" + term, carole(), null, null))).isEqualTo(403);
        String bob = FullContext.userToken(FullContext.REALM_B, "sub-b");
        EntityExchangeResult<String> other = this.client.get().uri("/api/v1/glossary/terms/" + term)
                .header("Authorization", "Bearer " + bob).header("X-Tenant", FullContext.TENANT_B).accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(status(other)).as("un autre locataire").isEqualTo(404);

        assertThat(status(call(HttpMethod.DELETE, "/glossary/terms/" + term, alice(), null, null))).isEqualTo(202);
        assertThat(status(get("/glossary/terms/" + term, alice()))).isEqualTo(404);
        assertThat(status(call(HttpMethod.DELETE, "/glossary/terms/" + term, alice(), null, null))).isEqualTo(404);
    }

    @Test
    @DisplayName("recherche : un lecteur d'UNE couche reçoit sa limite pleine de tables lisibles (le droit filtre AVANT la limite)")
    void searchRightsBeforeLimit() {
        String d1 = database(this.l1, "gov-d1-" + this.suffix);
        String d2 = database(this.l2, "gov-d2-" + this.suffix);
        for (int i = 0; i < 3; i++) {
            table(this.l1, d1, "gov-lisible-" + i);
        }
        for (int i = 0; i < 4; i++) {
            // créées APRÈS : plus récentes, elles prenaient les places de la limite avant le correctif
            table(this.l2, d2, "gov-cachee-" + i);
        }
        JsonNode found = body(get("/tables?search=gov-&limit=3", dora()));
        assertThat(found.findValuesAsString("table")).containsExactlyInAnyOrder("gov-lisible-0", "gov-lisible-1", "gov-lisible-2");
        JsonNode facets = body(get("/tables/facets?search=gov-", dora()));
        assertThat(facets.get("total").asLong()).isEqualTo(3);
        assertThat(facets.get("facets").get("layer").findValuesAsString("value")).containsExactly("gov-l1-" + this.suffix);
        // alice (tout le locataire) voit les 7
        assertThat(body(get("/tables/facets?search=gov-", alice())).get("total").asLong()).isGreaterThanOrEqualTo(7);
        // dora ne lit pas l2
        assertThat(status(get("/layers/" + this.l2, dora()))).isEqualTo(403);
    }

    @Test
    @DisplayName("synchronisation et sous-ressources : 501 sans Iceberg, couche non synchronisée 400, table sans moteur 400, usages 501, carole 403")
    void synchronizationAndInsights() {
        EntityExchangeResult<String> sync = call(HttpMethod.POST, "/layers/iceberg/synchronization", alice(), null, null);
        assertThat(status(sync)).as(sync.getResponseBody()).isEqualTo(501);
        assertThat(sync.getResponseBody()).contains("feature_disabled");
        EntityExchangeResult<String> last = get("/layers/iceberg/synchronization", alice());
        assertThat(status(last)).as(last.getResponseBody()).isEqualTo(200);
        assertThat(body(last).get("status").asString()).isEqualTo("disabled");
        EntityExchangeResult<String> notSynced = call(HttpMethod.POST, "/layers/" + this.l1 + "/synchronization", alice(), null, null);
        assertThat(status(notSynced)).isEqualTo(400);
        assertThat(body(notSynced).get("code").asString()).isEqualTo("LAYER_NOT_SYNCHRONIZED");
        assertThat(status(call(HttpMethod.POST, "/layers/" + this.l1 + "/synchronization", carole(), null, null))).isEqualTo(403);
        assertThat(status(call(HttpMethod.POST, "/layers/iceberg/synchronization", carole(), null, null))).isEqualTo(403);
        assertThat(status(call(HttpMethod.POST, "/layers/inexistante-" + this.suffix + "/synchronization", alice(), null, null))).isEqualTo(404);

        String db = database(this.l1, "gov-di-" + this.suffix);
        String table = table(this.l1, db, "gov-manuelle");
        String base = "/layers/" + this.l1 + "/databases/" + db + "/tables/" + table;
        for (String sub : new String[]{"/snapshots", "/statistics", "/preview?limit=5"}) {
            EntityExchangeResult<String> r = get(base + sub, alice());
            assertThat(status(r)).as(sub + " " + r.getResponseBody()).isEqualTo(400);
            assertThat(body(r).get("code").asString()).isEqualTo("TABLE_WITHOUT_ENGINE");
            assertThat(status(get(base + sub, carole()))).as(sub).isEqualTo(403);
        }
        assertThat(status(get(base + "/preview?limit=abc", alice()))).isEqualTo(400);
        EntityExchangeResult<String> usage = get(base + "/usage", alice());
        assertThat(status(usage)).isEqualTo(501);
        assertThat(status(get(base + "/usage", carole()))).isEqualTo(403);
        assertThat(status(get("/layers/" + this.l1 + "/databases/" + db + "/tables/absente/snapshots", alice()))).isEqualTo(404);
    }

    @Test
    @DisplayName("noms réservés : un utilisateur ne crée pas la couche iceberg ni lineage (400 LAYER_NAME_RESERVED, rien créé) ; carole 403 d'abord")
    void reservedLayerNames() {
        for (String reserved : new String[]{"iceberg", "lineage", "Iceberg"}) {
            String before = FullContext.queryString("select count(*)::text from s_meta.layer where tenant_id = '" + TENANT_A
                    + "' and lower(technical_name) = '" + reserved.toLowerCase(java.util.Locale.ROOT) + "'");
            EntityExchangeResult<String> r = call(HttpMethod.POST, "/layers", alice(), "application/vnd.graal.systems.v1.layer+json",
                    "{\"name\":\"gov-pirate\",\"technical_name\":\"" + reserved + "\",\"description\":\"x\"}");
            assertThat(status(r)).as(reserved + " " + r.getResponseBody()).isEqualTo(400);
            assertThat(body(r).get("code").asString()).isEqualTo("LAYER_NAME_RESERVED");
            assertThat(FullContext.queryString("select count(*)::text from s_meta.layer where tenant_id = '" + TENANT_A
                    + "' and lower(technical_name) = '" + reserved.toLowerCase(java.util.Locale.ROOT) + "'")).isEqualTo(before);
            assertThat(status(call(HttpMethod.POST, "/layers", carole(), "application/vnd.graal.systems.v1.layer+json",
                    "{\"name\":\"gov-pirate\",\"technical_name\":\"" + reserved + "\",\"description\":\"x\"}"))).isEqualTo(403);
        }
    }

    @Test
    @DisplayName("une lecture n'écrit plus : GET /layers/default absente → 404, et aucune couche créée")
    void readsDoNotWrite() {
        String before = FullContext.queryString("select count(*)::text from s_meta.layer where tenant_id = '" + TENANT_A + "' and technical_name = 'default'");
        if ("0".equals(before)) {
            assertThat(status(get("/layers/default", alice()))).isEqualTo(404);
            assertThat(status(get("/layers/default/databases/default", alice()))).isEqualTo(404);
            assertThat(FullContext.queryString("select count(*)::text from s_meta.layer where tenant_id = '" + TENANT_A + "' and technical_name = 'default'"))
                    .isEqualTo("0");
        }
        String db = database(this.l1, "gov-dd-" + this.suffix);
        assertThat(status(get("/layers/" + this.l1 + "/databases/default", alice()))).isEqualTo(404);
        assertThat(FullContext.queryString("select count(*)::text from s_meta.database where layer_id = '" + this.l1 + "'")).isEqualTo("1");
        assertThat(db).isNotBlank();
    }
}

package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le volet social de bout en bout, dans le vrai contexte (feat/social, 2026-10-06) : les activités
 * écrites par le domaine (PATCH d'un projet, suppression d'un job), la timeline et sa pagination,
 * commentaires, réactions, abonnements — et les refus : sans droit de lecture, d'un autre locataire,
 * d'un autre auteur.
 *
 * <p>Les personnages, dans le locataire A : alice (Tenant Administrator), felix (Project Reader du
 * projet du test et de lui seul), carole (aucune affectation) ; bob est le Tenant Administrator du
 * locataire B. Chaque test crée son projet : la base est partagée par toute la JVM.</p>
 */
class SocialContextTest extends FullContextTest {

    static final String TENANT_A = FullContext.TENANT_A;
    static final String TENANT_B = FullContext.TENANT_B;
    static final String FELIX = "c7s-user-f";
    static final MediaType PROJECT = MediaType.parseMediaType("application/vnd.graal.systems.v1.project+json");
    static final MediaType PATCH = MediaType.parseMediaType("application/json-patch+json");

    private final ObjectMapper json = new ObjectMapper();

    private String project;
    private String job;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
        this.project = "c7s-projet-" + UUID.randomUUID();
        this.job = "c7s-job-" + UUID.randomUUID();
        FullContext.sql(
                "insert into s_iam.\"user\"(id, tenant_id, remote_user_id, username, password, email, locked, created, updated) values "
                        + "('" + FELIX + "', '" + TENANT_A + "', 'sub-f-social', 'felix', '***************', 'felix@graal.test', false, now(), now()) "
                        + "on conflict do nothing",
                "insert into s_system.project(id, tenant_id, name, description, scope, created, updated, locked, favorite, badge, owner) values "
                        + "('" + this.project + "', '" + TENANT_A + "', 'Projet social', 'avant', 'user', now(), now(), false, false, '#0a0a0a', 'c7-user-a')",
                "insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                        + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                        + "('" + this.job + "', '" + FullContext.IDENTITY_A + "', 'user', '" + TENANT_A + "', '" + this.project + "', now(), 'social', 0, '{}', '{}', "
                        + "'" + this.job + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'c7-user-a', false)",
                // felix : Project Reader de CE projet seulement
                "insert into s_iam.role_assignment(id, tenant_id, role_id, principal_id, principal_type, resource_id, resource_type, created, updated) values "
                        + "('" + UUID.randomUUID() + "', '" + TENANT_A + "', '0000-0000-0000-0007', '" + FELIX + "', 'user', '" + this.project + "', 'project', now(), now())");
    }

    // --- outillage -----------------------------------------------------------------------------

    private static String alice() {
        return FullContext.userToken(FullContext.REALM_A, "sub-a");
    }

    private static String carole() {
        return FullContext.userToken(FullContext.REALM_A, "sub-c");
    }

    private static String felix() {
        return FullContext.userToken(FullContext.REALM_A, "sub-f-social");
    }

    private static String bob() {
        return FullContext.userToken(FullContext.REALM_B, "sub-b");
    }

    private EntityExchangeResult<String> call(HttpMethod method, String uri, String token, String tenant, String body) {
        var spec = this.client.method(method).uri("/api/v1" + uri)
                .header("Authorization", "Bearer " + token).header("X-Tenant", tenant)
                .accept(MediaType.ALL);
        return (body == null ? spec : spec.contentType(MediaType.APPLICATION_JSON).bodyValue(body))
                .exchange().expectBody(String.class).returnResult();
    }

    private EntityExchangeResult<String> get(String uri, String token) {
        return call(HttpMethod.GET, uri, token, TENANT_A, null);
    }

    private int status(EntityExchangeResult<String> result) {
        return result.getStatus().value();
    }

    private JsonNode body(EntityExchangeResult<String> result) {
        return this.json.readTree(result.getResponseBody() == null ? "null" : result.getResponseBody());
    }

    private String code(EntityExchangeResult<String> result) {
        JsonNode node = body(result);
        return node.has("code") ? node.get("code").asString() : "";
    }

    /** Un PATCH du projet par alice, par l'API : le domaine écrit l'activité {@code projectupdate}. */
    private void patchProject(String description) {
        EntityExchangeResult<String> patched = this.client.patch().uri("/api/v1/projects/" + this.project)
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A)
                .contentType(PATCH).accept(PROJECT)
                .bodyValue("[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"" + description + "\"}]")
                .exchange().expectBody(String.class).returnResult();
        assertThat(status(patched)).as(patched.getResponseBody()).isEqualTo(200);
    }

    private JsonNode timeline(String token, String type, String id) {
        EntityExchangeResult<String> r = get("/activities?resource_type=" + type + "&resource_id=" + id, token);
        assertThat(status(r)).as(r.getResponseBody()).isEqualTo(200);
        return body(r);
    }

    private static List<String> verbs(JsonNode activities) {
        List<String> verbs = new ArrayList<>();
        activities.forEach(a -> verbs.add(a.get("data").get("verb").asString()));
        return verbs;
    }

    /** L'identifiant de la dernière activité {@code projectupdate} du projet. */
    private String lastUpdate() {
        patchProject("social-" + UUID.randomUUID());
        JsonNode activities = timeline(alice(), "project", this.project);
        for (JsonNode activity : activities) {
            if ("projectupdate".equals(activity.get("data").get("verb").asString())) {
                return activity.get("id").asString();
            }
        }
        throw new AssertionError("aucune activité projectupdate : " + activities);
    }

    // --- timeline ------------------------------------------------------------------------------

    @Test
    @DisplayName("timeline : le PATCH d'un projet écrit une activité, que lisent ceux qui lisent le projet, et eux seuls")
    void theDomainWritesActivitiesThatOnlyReadersSee() {
        patchProject("après");

        JsonNode activities = timeline(alice(), "project", this.project);
        assertThat(verbs(activities)).contains("projectupdate");
        JsonNode update = activities.get(0);
        assertThat(update.get("data").get("target").get("id").asString()).isEqualTo(this.project);
        assertThat(update.get("data").get("actor").get("id").asString()).isEqualTo("c7-user-a");
        assertThat(update.has("time")).isTrue();
        assertThat(update.get("reaction_count").isArray()).isTrue();

        assertThat(verbs(timeline(felix(), "project", this.project))).as("felix, Project Reader").contains("projectupdate");
        assertThat(status(get("/activities?resource_type=project&resource_id=" + this.project, carole())))
                .as("carole, sans affectation").isEqualTo(403);
        assertThat(status(call(HttpMethod.GET, "/activities?resource_type=project&resource_id=" + this.project, bob(), TENANT_B, null)))
                .as("bob, chez B : le projet de A n'existe pas").isEqualTo(404);
        assertThat(status(call(HttpMethod.GET, "/activities?resource_type=project&resource_id=" + this.project, bob(), TENANT_A, null)) / 100)
                .as("bob, jeton du realm B présenté chez A").isEqualTo(4);
        assertThat(status(get("/activities?resource_type=project", alice()))).as("resource_id manquant").isEqualTo(400);
        assertThat(status(get("/activities?resource_type=dataset&resource_id=" + this.project, alice()))).as("type inconnu").isEqualTo(400);
    }

    @Test
    @DisplayName("timeline : la suppression d'un job reste visible dans celle de son projet ; X-Cursor pagine")
    void deletionsStayVisibleAndTheCursorPaginates() {
        patchProject("un");
        EntityExchangeResult<String> deleted = call(HttpMethod.DELETE, "/jobs/" + this.job, alice(), TENANT_A, null);
        assertThat(status(deleted)).as(deleted.getResponseBody()).isEqualTo(202);

        JsonNode activities = timeline(felix(), "project", this.project);
        assertThat(verbs(activities)).as("job disparu : l'activité se lit par son projet").contains("jobdeletion", "projectupdate");

        EntityExchangeResult<String> first = get("/activities?resource_type=project&resource_id=" + this.project + "&batch_size=1", alice());
        assertThat(body(first)).hasSize(1);
        String cursor = first.getResponseHeaders().getFirst("X-Cursor");
        assertThat(cursor).as("curseur de la page suivante").isNotBlank();
        EntityExchangeResult<String> second = this.client.get().uri("/api/v1/activities?resource_type=project&resource_id=" + this.project + "&batch_size=1")
                .header("Authorization", "Bearer " + alice()).header("X-Tenant", TENANT_A).header("X-Cursor", cursor)
                .exchange().expectBody(String.class).returnResult();
        assertThat(body(second)).hasSize(1);
        assertThat(body(second).get(0).get("id").asString()).isNotEqualTo(body(first).get(0).get("id").asString());

        JsonNode filtered = timeline(alice(), "project", this.project + "&activity_type=jobdeletion");
        assertThat(verbs(filtered)).containsOnly("jobdeletion");
    }

    @Test
    @DisplayName("résumé et années : le décompte du jour, l'année de création ; mêmes refus que la timeline")
    void summaryAndYears() {
        patchProject("résumé");
        EntityExchangeResult<String> summary = get("/activities/" + this.project + "/summary?resource_type=project", alice());
        assertThat(status(summary)).as(summary.getResponseBody()).isEqualTo(200);
        assertThat(body(summary).get("sum_contributions").asLong()).isGreaterThanOrEqualTo(1);
        assertThat(body(summary).get("timeline_summary").get(0).get("date").asString())
                .isEqualTo(LocalDate.now(ZoneOffset.UTC).toString());

        int year = LocalDate.now(ZoneOffset.UTC).getYear();
        EntityExchangeResult<String> years = get("/resources/" + this.project + "/years?resource_type=project", felix());
        assertThat(status(years)).as(years.getResponseBody()).isEqualTo(200);
        assertThat(body(years).toString()).contains(String.valueOf(year));

        assertThat(status(get("/activities/" + this.project + "/summary?resource_type=project", carole()))).isEqualTo(403);
        assertThat(status(get("/resources/" + this.project + "/years?resource_type=project", carole()))).isEqualTo(403);
        assertThat(status(call(HttpMethod.GET, "/resources/" + this.project + "/years?resource_type=project", bob(), TENANT_B, null))).isEqualTo(404);
    }

    @Test
    @DisplayName("POST /activities : réservé à la plateforme")
    void onlyThePlatformWritesAnActivityByHand() {
        String body = "{\"data\":{\"verb\":\"projectupdate\",\"target\":{\"type\":\"project\",\"id\":\"" + this.project + "\"}}}";
        assertThat(status(call(HttpMethod.POST, "/activities", alice(), TENANT_A, body))).as("Tenant Administrator").isEqualTo(403);

        String admin = FullContext.platformAdminToken();
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/activities", admin, FullContext.ADMIN_TENANT,
                "{\"data\":{\"verb\":\"projectupdate\",\"note\":\"à la main\",\"target\":{\"type\":\"project\",\"id\":\"" + FullContext.ADMIN_PROJECT + "\"}}}");
        assertThat(status(created)).as(created.getResponseBody()).isEqualTo(201);
        assertThat(body(created).get("data").get("note").asString()).isEqualTo("à la main");
        assertThat(status(call(HttpMethod.POST, "/activities", admin, FullContext.ADMIN_TENANT, "{\"data\":{\"target\":{\"type\":\"project\",\"id\":\"x\"}}}")))
                .as("verbe manquant").isEqualTo(400);
        assertThat(status(call(HttpMethod.POST, "/activities", admin, FullContext.ADMIN_TENANT,
                "{\"data\":{\"verb\":\"projectupdate\",\"target\":{\"type\":\"project\",\"id\":\"" + this.project + "\"}}}")))
                .as("cible d'un autre locataire").isEqualTo(404);
    }

    // --- commentaires --------------------------------------------------------------------------

    @Test
    @DisplayName("commentaires : créer, lire, modifier et supprimer — l'auteur seul modifie ; refus sans droit et hors locataire")
    void comments() {
        String activity = lastUpdate();
        String uri = "/activities/" + activity + "/comments";

        EntityExchangeResult<String> created = call(HttpMethod.POST, uri, alice(), TENANT_A, "{\"comment\":\"premier\"}");
        assertThat(status(created)).as(created.getResponseBody()).isEqualTo(200);
        JsonNode comment = body(created).get(0);
        String id = comment.get("id").asString();
        assertThat(comment.get("comment").asString()).isEqualTo("premier");
        assertThat(comment.get("user_id").asString()).isEqualTo("c7-user-a");
        assertThat(comment.has("create_time") && comment.has("last_update")).isTrue();

        assertThat(body(get(uri, felix())).get(0).get("id").asString()).as("felix lit").isEqualTo(id);
        assertThat(status(call(HttpMethod.POST, uri, felix(), TENANT_A, "{\"comment\":\"second\"}"))).as("felix commente").isEqualTo(200);

        EntityExchangeResult<String> foreignEdit = call(HttpMethod.PUT, uri + "/" + id, felix(), TENANT_A, "{\"comment\":\"détourné\"}");
        assertThat(status(foreignEdit)).as("felix modifie le commentaire d'alice").isEqualTo(403);
        assertThat(code(foreignEdit)).isEqualTo("UNAUTHORIZED");
        assertThat(status(call(HttpMethod.DELETE, uri + "/" + id, felix(), TENANT_A, null))).as("felix supprime celui d'alice").isEqualTo(403);

        EntityExchangeResult<String> edited = call(HttpMethod.PUT, uri + "/" + id, alice(), TENANT_A, "{\"comment\":\"corrigé\"}");
        assertThat(status(edited)).as(edited.getResponseBody()).isEqualTo(201);
        assertThat(edited.getResponseBody()).contains("corrigé").doesNotContain("premier");

        assertThat(status(call(HttpMethod.POST, uri, alice(), TENANT_A, "{\"comment\":\"  \"}"))).as("commentaire vide").isEqualTo(400);
        assertThat(status(get(uri, carole()))).as("carole").isEqualTo(404);
        assertThat(status(call(HttpMethod.POST, uri, carole(), TENANT_A, "{\"comment\":\"intruse\"}"))).as("carole commente").isEqualTo(404);
        assertThat(status(call(HttpMethod.GET, uri, bob(), TENANT_B, null))).as("bob, chez B").isEqualTo(404);
        assertThat(status(call(HttpMethod.PUT, uri + "/" + UUID.randomUUID(), alice(), TENANT_A, "{\"comment\":\"x\"}"))).as("commentaire inconnu").isEqualTo(404);

        assertThat(status(call(HttpMethod.DELETE, uri + "/" + id, alice(), TENANT_A, null))).isEqualTo(204);
        assertThat(get(uri, alice()).getResponseBody()).doesNotContain(id);
        assertThat(status(call(HttpMethod.DELETE, uri + "/" + id, alice(), TENANT_A, null))).as("déjà supprimé").isEqualTo(404);
    }

    // --- réactions -----------------------------------------------------------------------------

    @Test
    @DisplayName("réactions : une par utilisateur, 201 puis 200, comptes et utilisateurs ; refus sans droit")
    void reactions() {
        String activity = lastUpdate();
        String uri = "/activities/" + activity + "/reactions";

        EntityExchangeResult<String> first = call(HttpMethod.POST, uri, felix(), TENANT_A, "{\"id\":\"like\"}");
        assertThat(status(first)).as(first.getResponseBody()).isEqualTo(201);
        assertThat(body(first).get(0).get("id").asString()).isEqualTo("like");
        assertThat(body(first).get(0).get("count").asLong()).isEqualTo(1);
        assertThat(status(call(HttpMethod.POST, uri, felix(), TENANT_A, "{\"id\":\"like\"}"))).as("même réaction").isEqualTo(200);
        assertThat(status(call(HttpMethod.POST, uri, alice(), TENANT_A, "{\"id\":\"like\"}"))).isEqualTo(201);

        JsonNode reactions = body(get(uri, alice()));
        assertThat(reactions.get(0).get("count").asLong()).isEqualTo(2);
        assertThat(reactions.get(0).get("users").toString()).contains(FELIX, "c7-user-a");
        assertThat(body(get("/activities?resource_type=project&resource_id=" + this.project, alice())).toString())
                .as("la timeline porte le compte").contains("\"reaction_count\":[{\"id\":\"like\",\"count\":2}]");

        // changer de réaction remplace la précédente
        assertThat(status(call(HttpMethod.POST, uri, felix(), TENANT_A, "{\"id\":\":tada:\"}"))).isEqualTo(201);
        assertThat(get(uri, alice()).getResponseBody()).contains(":tada:");

        assertThat(status(call(HttpMethod.POST, uri, alice(), TENANT_A, "{\"id\":\"<script>\"}"))).as("nom invalide").isEqualTo(400);
        assertThat(status(call(HttpMethod.POST, uri, carole(), TENANT_A, "{\"id\":\"like\"}"))).as("carole").isEqualTo(404);
        assertThat(status(call(HttpMethod.GET, uri, bob(), TENANT_B, null))).as("bob, chez B").isEqualTo(404);

        assertThat(status(call(HttpMethod.DELETE, uri + "/:tada:", felix(), TENANT_A, null))).isEqualTo(204);
        assertThat(status(call(HttpMethod.DELETE, uri + "/:tada:", felix(), TENANT_A, null))).as("déjà retirée").isEqualTo(404);
        assertThat(status(call(HttpMethod.DELETE, uri + "/like", carole(), TENANT_A, null))).as("carole").isEqualTo(404);
    }

    // --- abonnements ---------------------------------------------------------------------------

    @Test
    @DisplayName("abonnements : suivre un projet et un job lisibles, la liste des abonnés, se désabonner ; refus sans droit et hors locataire")
    void follows() {
        String followers = "/projects/" + this.project + "/followers";

        EntityExchangeResult<String> created = call(HttpMethod.POST, followers, felix(), TENANT_A, null);
        assertThat(status(created)).as(created.getResponseBody()).isEqualTo(201);
        JsonNode follow = body(created);
        assertThat(follow.get("id").asString()).isNotBlank();
        assertThat(follow.get("tenant_id").asString()).isEqualTo(TENANT_A);
        assertThat(follow.get("resource").get("id").asString()).isEqualTo(this.project);
        assertThat(follow.get("resource").get("type").asString()).isEqualTo("project");
        assertThat(follow.get("follower").get("id").asString()).isEqualTo(FELIX);
        assertThat(FullContext.queryString("select count(*)::text from s_system.follow where id = '" + follow.get("id").asString() + "'")).isEqualTo("1");
        assertThat(status(call(HttpMethod.POST, followers, felix(), TENANT_A, null))).as("déjà abonné").isEqualTo(200);

        assertThat(get(followers, alice()).getResponseBody()).contains(FELIX);
        assertThat(status(call(HttpMethod.POST, "/jobs/" + this.job + "/followers", felix(), TENANT_A, null))).as("job lu par son projet").isEqualTo(201);
        assertThat(body(get("/users/" + FELIX + "/following", felix())).toString()).contains(this.project, this.job);

        // la timeline de felix porte les activités des ressources qu'il suit
        patchProject("suivi");
        assertThat(verbs(timeline(felix(), "user", FELIX))).contains("projectupdate", "projectfollow", "jobfollow");

        assertThat(status(call(HttpMethod.POST, followers, carole(), TENANT_A, null))).as("carole suit").isEqualTo(403);
        assertThat(status(get(followers, carole()))).as("carole lit les abonnés").isEqualTo(403);
        assertThat(status(get("/users/" + FELIX + "/following", carole()))).as("carole lit les abonnements de felix").isEqualTo(403);
        assertThat(status(call(HttpMethod.POST, followers, bob(), TENANT_B, null))).as("bob, chez B").isEqualTo(404);
        assertThat(status(call(HttpMethod.GET, followers, bob(), TENANT_B, null))).as("bob lit, chez B").isEqualTo(404);
        assertThat(status(call(HttpMethod.POST, "/catalogs/" + UUID.randomUUID() + "/followers", alice(), TENANT_A, null))).as("catalogue inconnu").isEqualTo(404);

        assertThat(status(call(HttpMethod.DELETE, "/following/projects/" + this.project, felix(), TENANT_A, null))).isEqualTo(204);
        assertThat(get(followers, alice()).getResponseBody()).doesNotContain(FELIX);
        assertThat(status(call(HttpMethod.DELETE, "/following/projects/" + this.project, felix(), TENANT_A, null))).as("plus abonné").isEqualTo(404);
        assertThat(status(call(HttpMethod.DELETE, "/following/jobs/" + this.job, carole(), TENANT_A, null))).as("carole ne suit rien").isEqualTo(404);
        assertThat(status(call(HttpMethod.DELETE, "/following/jobs/" + this.job, felix(), TENANT_A, null))).isEqualTo(204);
    }

    @Test
    @DisplayName("abonnements à un utilisateur : /user/read ou soi-même ; personne ne se suit lui-même")
    void followingUsers() {
        EntityExchangeResult<String> created = call(HttpMethod.POST, "/users/" + FELIX + "/followers", alice(), TENANT_A, null);
        assertThat(status(created)).as(created.getResponseBody()).isIn(200, 201);
        assertThat(get("/users/" + FELIX + "/followers", felix()).getResponseBody()).as("felix lit ses abonnés").contains("c7-user-a");

        assertThat(status(call(HttpMethod.POST, "/users/c7-user-a/followers", alice(), TENANT_A, null))).as("se suivre").isEqualTo(400);
        assertThat(status(call(HttpMethod.POST, "/users/c7-user-a/followers", felix(), TENANT_A, null))).as("felix, sans /user/read").isEqualTo(403);
        assertThat(status(call(HttpMethod.POST, "/users/c7-user-b/followers", alice(), TENANT_A, null))).as("bob est chez B").isEqualTo(404);

        assertThat(status(call(HttpMethod.DELETE, "/following/users/" + FELIX, alice(), TENANT_A, null))).isEqualTo(204);
    }
}

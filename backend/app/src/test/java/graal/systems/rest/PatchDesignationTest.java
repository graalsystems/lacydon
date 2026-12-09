// SPDX-License-Identifier: Apache-2.0
package graal.systems.rest;

import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Audit du 2026-10-02 (lot A) : un PATCH ne change jamais ce qui DÉSIGNE la ressource. Les managers
 * vérifient le droit sur l'objet lu (l'id de l'URL) puis écrivent l'objet patché : `replace /id`
 * réécrivait une autre ressource, `replace /project_id` déplaçait un job hors du projet vérifié.
 */
class PatchDesignationTest {

    private static final ObjectMapper MAPPER;

    static {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        MAPPER = builder.build();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"Job", "JobRun", "Project", "Bridge", "Bucket", "Workspace", "Infrastructure",
            "DataWarehouse", "Endpoint", "Stream", "Graph", "Experiment", "Workflow"})
    @DisplayName("replace /id, /project_id, /created et add /tenant_id sont sans effet ; /name, si")
    void designationSurvivesThePatch(String simpleName) throws Exception {
        Class<?> type = Class.forName("graal.systems.system." + simpleName);
        Object entity = MAPPER.readValue("""
                {"id": "le-mien", "project_id": "p-mien", "projectId": "p-mien", "name": "avant", "created": "2026-10-01T00:00:00Z"}
                """, type);
        String patch = """
                [{"op": "add", "path": "/id", "value": "celui-d-un-autre"},
                 {"op": "add", "path": "/project_id", "value": "p-autre"},
                 {"op": "add", "path": "/tenant_id", "value": "autre-locataire"},
                 {"op": "add", "path": "/created", "value": "2020-01-01T00:00:00Z"},
                 {"op": "add", "path": "/name", "value": "apres"}]""";
        Object patched = applyPatch(entity, patch, type);
        String json = MAPPER.writeValueAsString(patched);
        assertThat(json).contains("\"le-mien\"").doesNotContain("celui-d-un-autre")
                .doesNotContain("p-autre").doesNotContain("autre-locataire").doesNotContain("2020-01-01");
        if (MAPPER.writeValueAsString(entity).contains("\"name\"")) {
            assertThat(json).contains("apres");
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("User : remote_user_id (le lien vers le compte Keycloak) sort en snake_case et ne se change pas par PATCH (dette 15)")
    void remoteUserIdIsSnakeCaseAndNotPatchable() throws Exception {
        graal.systems.core.User user = new graal.systems.core.User();
        user.setId("u-1");
        user.setRemoteUserId("sub-moi");
        user.setEmail("avant@graal.test");
        String json = MAPPER.writeValueAsString(user);
        assertThat(json).contains("\"remote_user_id\":\"sub-moi\"").doesNotContain("remoteUserId");

        graal.systems.core.User patched = applyPatch(user, """
                [{"op": "replace", "path": "/remote_user_id", "value": "sub-d-un-autre"},
                 {"op": "add", "path": "/remoteUserId", "value": "sub-d-un-autre"},
                 {"op": "replace", "path": "/email", "value": "apres@graal.test"}]""", graal.systems.core.User.class);
        assertThat(patched.getRemoteUserId()).isEqualTo("sub-moi");
        assertThat(patched.getEmail()).isEqualTo("apres@graal.test");

        user.setRemoteUserId(null);
        assertThat(MAPPER.writeValueAsString(user)).as("inconnu : omis (NON_EMPTY)").doesNotContain("remote_user_id");
    }

    @SuppressWarnings("unchecked")
    private static <T> T applyPatch(Object entity, String patch, Class<T> type) {
        return JsonUtils.applyPatch(MAPPER, JsonUtils.toJsonPatch(MAPPER.readTree(patch)), (T) entity, type);
    }
}

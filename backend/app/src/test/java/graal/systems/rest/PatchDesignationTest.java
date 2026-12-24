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
 * Audit of 2026-10-02 (lot A): a PATCH never changes what DESIGNATES the resource. The managers
 * check the permission on the object read (the URL's id) then write the patched object: `replace /id`
 * rewrote another resource, `replace /project_id` moved a job out of the checked project.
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
    @DisplayName("replace /id, /project_id, /created and add /tenant_id have no effect; /name does")
    void designationSurvivesThePatch(String simpleName) throws Exception {
        Class<?> type = Class.forName("graal.systems.system." + simpleName);
        Object entity = MAPPER.readValue("""
                {"id": "mine", "project_id": "p-mien", "projectId": "p-mien", "name": "before", "created": "2026-10-01T00:00:00Z"}
                """, type);
        String patch = """
                [{"op": "add", "path": "/id", "value": "another-ones"},
                 {"op": "add", "path": "/project_id", "value": "p-other"},
                 {"op": "add", "path": "/tenant_id", "value": "other-tenant"},
                 {"op": "add", "path": "/created", "value": "2020-01-01T00:00:00Z"},
                 {"op": "add", "path": "/name", "value": "after"}]""";
        Object patched = applyPatch(entity, patch, type);
        String json = MAPPER.writeValueAsString(patched);
        assertThat(json).contains("\"mine\"").doesNotContain("another-ones")
                .doesNotContain("p-other").doesNotContain("other-tenant").doesNotContain("2020-01-01");
        if (MAPPER.writeValueAsString(entity).contains("\"name\"")) {
            assertThat(json).contains("after");
        }
    }

    @org.junit.jupiter.api.Test
    @DisplayName("User: remote_user_id (the link to the Keycloak account) comes out in snake_case and cannot be changed by PATCH (debt 15)")
    void remoteUserIdIsSnakeCaseAndNotPatchable() throws Exception {
        graal.systems.core.User user = new graal.systems.core.User();
        user.setId("u-1");
        user.setRemoteUserId("sub-moi");
        user.setEmail("before@graal.test");
        String json = MAPPER.writeValueAsString(user);
        assertThat(json).contains("\"remote_user_id\":\"sub-moi\"").doesNotContain("remoteUserId");

        graal.systems.core.User patched = applyPatch(user, """
                [{"op": "replace", "path": "/remote_user_id", "value": "sub-of-another"},
                 {"op": "add", "path": "/remoteUserId", "value": "sub-of-another"},
                 {"op": "replace", "path": "/email", "value": "after@graal.test"}]""", graal.systems.core.User.class);
        assertThat(patched.getRemoteUserId()).isEqualTo("sub-moi");
        assertThat(patched.getEmail()).isEqualTo("after@graal.test");

        user.setRemoteUserId(null);
        assertThat(MAPPER.writeValueAsString(user)).as("unknown: omitted (NON_EMPTY)").doesNotContain("remote_user_id");
    }

    @SuppressWarnings("unchecked")
    private static <T> T applyPatch(Object entity, String patch, Class<T> type) {
        return JsonUtils.applyPatch(MAPPER, JsonUtils.toJsonPatch(MAPPER.readTree(patch)), (T) entity, type);
    }
}

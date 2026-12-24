// SPDX-License-Identifier: Apache-2.0
package graal.systems.rest;

import com.github.fge.jsonpatch.JsonPatchException;
import graal.systems.core.Identity;
import graal.systems.core.KubernetesTarget;
import graal.systems.system.Device;
import graal.systems.system.json.CoreJacksonConfigurer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Audit of 2026-10-25 (follow-up to ADR 0088): a JSON Patch never READS a field that the public view hides.
 * The patched document is the whole entity: {@code copy /secret → /description} returned the UNSEALED secret
 * of an identity in the response (public view), {@code copy /target → /description} a device's kubeconfig.
 */
class PatchHiddenFieldsTest {

    private static final ObjectMapper MAPPER;

    static {
        JsonMapper.Builder builder = JsonMapper.builder();
        CoreJacksonConfigurer.configure(builder);
        MAPPER = builder.build();
    }

    private static Identity identity() {
        Identity identity = new Identity();
        identity.setId("i-1");
        identity.setName("robot");
        identity.setDescription("before");
        identity.setSecret("clear-text-secret");
        return identity;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "[{\"op\": \"copy\", \"from\": \"/secret\", \"path\": \"/description\"}]",
            "[{\"op\": \"move\", \"from\": \"/secret\", \"path\": \"/description\"}]",
            "[{\"op\": \"test\", \"path\": \"/secret\", \"value\": \"clear-text-secret\"}]",
            "[{\"op\": \"copy\", \"from\": \"\", \"path\": \"/description\"}]",
            "[{\"op\": \"copy\", \"from\": \"/metadata\", \"path\": \"/description\"}]"})
    @DisplayName("Identity: copy / move / test of an internal field (or of the root) are refused")
    void identitySecretIsNeverRead(String patch) {
        Identity identity = identity();
        identity.setMetadata(new graal.systems.core.Metadata());
        assertThatThrownBy(() -> applyPatch(identity, patch, Identity.class))
                .isInstanceOf(JsonPatchException.class)
                .hasMessageContaining("not readable")
                .hasMessageNotContaining("clear-text-secret");
        assertThat(identity.getSecret()).as("the entity read is intact").isEqualTo("clear-text-secret");
    }

    @Test
    @DisplayName("Identity: copy of a public field, test of a public field and write remain allowed")
    void publicFieldsStayPatchable() throws Exception {
        Identity patched = applyPatch(identity(), """
                [{"op": "test", "path": "/name", "value": "robot"},
                 {"op": "copy", "from": "/name", "path": "/description"}]""", Identity.class);
        assertThat(patched.getDescription()).isEqualTo("robot");
        assertThat(patched.getSecret()).as("the internal field is kept as is").isEqualTo("clear-text-secret");
    }

    @Test
    @DisplayName("Device: the target (kubeconfig, internal) cannot be copied; it can always be replaced")
    void deviceTargetIsNeverRead() throws Exception {
        Device device = new Device();
        device.setId("d-1");
        device.setName("edge");
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("clear-text-kubeconfig");
        device.setTarget(target);
        for (String from : new String[]{"/target", "/target/kubeconfig"}) {
            assertThatThrownBy(() -> applyPatch(device, "[{\"op\": \"copy\", \"from\": \"" + from + "\", \"path\": \"/description\"}]", Device.class))
                    .isInstanceOf(JsonPatchException.class)
                    .hasMessageNotContaining("clear-text-kubeconfig");
        }
        Device patched = applyPatch(device, "[{\"op\": \"replace\", \"path\": \"/name\", \"value\": \"edge-2\"}]", Device.class);
        assertThat(patched.getName()).isEqualTo("edge-2");
    }

    @Test
    @DisplayName("Device: replace of an internal value (the target namespace) allowed, the kubeconfig kept")
    void hiddenValuesStayWritable() throws Exception {
        Device device = new Device();
        device.setId("d-1");
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("clear-text-kubeconfig");
        target.setNamespace("before");
        device.setTarget(target);
        Device patched = applyPatch(device, "[{\"op\": \"replace\", \"path\": \"/target/namespace\", \"value\": \"after\"}]", Device.class);
        KubernetesTarget after = (KubernetesTarget) patched.getTarget();
        assertThat(after.getNamespace()).isEqualTo("after");
        assertThat(after.getKubeconfig()).isEqualTo("clear-text-kubeconfig");
    }

    @Test
    @DisplayName("Identity: remoteIdentityId (the Keycloak client) is not rewritten by PATCH")
    void remoteIdentityIdIsNotPatchable() throws Exception {
        Identity identity = identity();
        identity.setRemoteIdentityId("kc-mien");
        Identity patched = applyPatch(identity, "[{\"op\": \"replace\", \"path\": \"/remote_identity_id\", \"value\": \"kc-other\"}]", Identity.class);
        assertThat(patched.getRemoteIdentityId()).isEqualTo("kc-mien");
    }

    /**
     * The review's bypasses (2026-10-25), on raw documents: an index that Jackson and fge do not read
     * the same way ({@code +1}), an index shifted by a prior {@code add}. The mask depends on no pointer.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "[{\"op\": \"copy\", \"from\": \"/items/+1/s\", \"path\": \"/description\"}]",
            "[{\"op\": \"add\", \"path\": \"/items/0\", \"value\": {}}, {\"op\": \"copy\", \"from\": \"/items/2/s\", \"path\": \"/description\"}]",
            "[{\"op\": \"move\", \"from\": \"/items\", \"path\": \"/other\"}]"})
    @DisplayName("array under a hidden field: no read, whatever the pointer")
    void arraysUnderHiddenFields(String patch) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper jackson2 = new com.fasterxml.jackson.databind.ObjectMapper();
        com.fasterxml.jackson.databind.JsonNode full = jackson2.readTree("{\"description\": \"d\", \"items\": [{\"s\": \"S0\"}, {\"s\": \"S1\"}]}");
        com.fasterxml.jackson.databind.JsonNode visible = jackson2.readTree("{\"description\": \"d\"}");
        com.github.fge.jsonpatch.JsonPatch jsonPatch = com.github.fge.jsonpatch.JsonPatch.fromJson(jackson2.readTree(patch));
        JsonUtils.HiddenValues hidden = new JsonUtils.HiddenValues();
        assertThatThrownBy(() -> hidden.restore(jsonPatch.apply(hidden.mask(full, visible, "")), ""))
                .isInstanceOf(JsonPatchException.class)
                .hasMessageNotContaining("S1");
    }

    @SuppressWarnings("unchecked")
    private static <T> T applyPatch(Object entity, String patch, Class<T> type) throws Exception {
        return JsonUtils.applyPatch(MAPPER, JsonUtils.toJsonPatch(MAPPER.readTree(patch)), (T) entity, type);
    }
}

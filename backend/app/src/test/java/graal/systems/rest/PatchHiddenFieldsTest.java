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
 * Audit du 2026-10-25 (suite de l'ADR 0088) : un JSON Patch ne LIT jamais un champ que la vue publique cache.
 * Le document patché est l'entité entière : {@code copy /secret → /description} rendait le secret DESCELLÉ
 * d'une identité dans la réponse (vue publique), {@code copy /target → /description} le kubeconfig d'un appareil.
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
        identity.setDescription("avant");
        identity.setSecret("secret-en-clair");
        return identity;
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "[{\"op\": \"copy\", \"from\": \"/secret\", \"path\": \"/description\"}]",
            "[{\"op\": \"move\", \"from\": \"/secret\", \"path\": \"/description\"}]",
            "[{\"op\": \"test\", \"path\": \"/secret\", \"value\": \"secret-en-clair\"}]",
            "[{\"op\": \"copy\", \"from\": \"\", \"path\": \"/description\"}]",
            "[{\"op\": \"copy\", \"from\": \"/metadata\", \"path\": \"/description\"}]"})
    @DisplayName("Identity : copy / move / test d'un champ interne (ou de la racine) sont refusés")
    void identitySecretIsNeverRead(String patch) {
        Identity identity = identity();
        identity.setMetadata(new graal.systems.core.Metadata());
        assertThatThrownBy(() -> applyPatch(identity, patch, Identity.class))
                .isInstanceOf(JsonPatchException.class)
                .hasMessageContaining("not readable")
                .hasMessageNotContaining("secret-en-clair");
        assertThat(identity.getSecret()).as("l'entité lue est intacte").isEqualTo("secret-en-clair");
    }

    @Test
    @DisplayName("Identity : copy d'un champ public, test d'un champ public et écriture restent permis")
    void publicFieldsStayPatchable() throws Exception {
        Identity patched = applyPatch(identity(), """
                [{"op": "test", "path": "/name", "value": "robot"},
                 {"op": "copy", "from": "/name", "path": "/description"}]""", Identity.class);
        assertThat(patched.getDescription()).isEqualTo("robot");
        assertThat(patched.getSecret()).as("le champ interne est conservé tel quel").isEqualTo("secret-en-clair");
    }

    @Test
    @DisplayName("Device : la cible (kubeconfig, interne) ne se copie pas ; elle se remplace toujours")
    void deviceTargetIsNeverRead() throws Exception {
        Device device = new Device();
        device.setId("d-1");
        device.setName("edge");
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("kubeconfig-en-clair");
        device.setTarget(target);
        for (String from : new String[]{"/target", "/target/kubeconfig"}) {
            assertThatThrownBy(() -> applyPatch(device, "[{\"op\": \"copy\", \"from\": \"" + from + "\", \"path\": \"/description\"}]", Device.class))
                    .isInstanceOf(JsonPatchException.class)
                    .hasMessageNotContaining("kubeconfig-en-clair");
        }
        Device patched = applyPatch(device, "[{\"op\": \"replace\", \"path\": \"/name\", \"value\": \"edge-2\"}]", Device.class);
        assertThat(patched.getName()).isEqualTo("edge-2");
    }

    @Test
    @DisplayName("Device : replace d'une valeur interne (le namespace de la cible) permis, le kubeconfig conservé")
    void hiddenValuesStayWritable() throws Exception {
        Device device = new Device();
        device.setId("d-1");
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("kubeconfig-en-clair");
        target.setNamespace("avant");
        device.setTarget(target);
        Device patched = applyPatch(device, "[{\"op\": \"replace\", \"path\": \"/target/namespace\", \"value\": \"apres\"}]", Device.class);
        KubernetesTarget after = (KubernetesTarget) patched.getTarget();
        assertThat(after.getNamespace()).isEqualTo("apres");
        assertThat(after.getKubeconfig()).isEqualTo("kubeconfig-en-clair");
    }

    @Test
    @DisplayName("Identity : remoteIdentityId (le client Keycloak) ne se réécrit pas par PATCH")
    void remoteIdentityIdIsNotPatchable() throws Exception {
        Identity identity = identity();
        identity.setRemoteIdentityId("kc-mien");
        Identity patched = applyPatch(identity, "[{\"op\": \"replace\", \"path\": \"/remote_identity_id\", \"value\": \"kc-autre\"}]", Identity.class);
        assertThat(patched.getRemoteIdentityId()).isEqualTo("kc-mien");
    }

    /**
     * Les contournements de la revue (2026-10-25), sur des documents bruts : un index que Jackson et fge ne lisent
     * pas pareil ({@code +1}), un index décalé par un {@code add} préalable. Le masque ne dépend d'aucun pointeur.
     */
    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "[{\"op\": \"copy\", \"from\": \"/items/+1/s\", \"path\": \"/description\"}]",
            "[{\"op\": \"add\", \"path\": \"/items/0\", \"value\": {}}, {\"op\": \"copy\", \"from\": \"/items/2/s\", \"path\": \"/description\"}]",
            "[{\"op\": \"move\", \"from\": \"/items\", \"path\": \"/other\"}]"})
    @DisplayName("tableau sous un champ caché : aucune lecture, quel que soit le pointeur")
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

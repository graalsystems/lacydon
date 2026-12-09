// SPDX-License-Identifier: Apache-2.0
package graal.systems.vault;

import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Le coffre des locataires injecté : le chiffrement en base, seul (ADR 0015). Le Vault hérité désigné par les
 * métadonnées est retiré (ADR 0095, 2026-10-27).
 */
class RoutingTenantSecretStoreTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        t.setMetadata(new Metadata());
        return t;
    }

    @Test
    void la_valeur_est_chiffree_en_base() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("energie-demo");

        store.sealInto(t, "agent-client-secret", "secret");

        String stored = t.getMetadata().any().get("agent-client-secret").toString();
        assertThat(stored).startsWith("enc:v2:");
        assertThat(store.isSealed(stored)).isTrue();
        assertThat(store.open(t, "agent-client-secret", stored)).isEqualTo("secret");
    }

    @Test
    void des_metadonnees_vault_endpoint_ne_designent_plus_rien() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("legacy");
        t.getMetadata().set("vault-endpoint", "https://vault.example");
        t.getMetadata().set("vault-token", "hvs.x");

        String stored = store.seal(t, "k", "clair");
        assertThat(stored).startsWith("enc:v2:");
        assertThat(store.open(t, "k", stored)).isEqualTo("clair");
    }

    @Test
    void une_sentinelle_du_legacy_n_est_jamais_prise_pour_une_valeur_claire() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("legacy-sans-vault");

        assertThat(store.isSealed(RoutingTenantSecretStore.SENTINEL_TENANT)).isTrue();
        assertThatThrownBy(() -> store.open(t, "k", RoutingTenantSecretStore.SENTINEL_TENANT))
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("legacy-vault-sentinel");
        assertThatThrownBy(() -> store.open(t, "k", RoutingTenantSecretStore.SENTINEL_PLATFORM))
                .isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    void une_metadonnee_ordinaire_traverse_telle_quelle() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("energie-demo");

        assertThat(store.isSealed("http://seaweedfs:8333")).isFalse();
        assertThat(store.open(t, "libraries-blob-storage-endpoint", "http://seaweedfs:8333")).isEqualTo("http://seaweedfs:8333");
    }
}

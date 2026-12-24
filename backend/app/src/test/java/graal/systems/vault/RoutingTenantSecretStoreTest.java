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
 * The injected tenant vault: database encryption alone (ADR 0015). The legacy Vault designated by the
 * metadata is removed (ADR 0095, 2026-10-27).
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
    void the_value_is_encrypted_in_the_database() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("energie-demo");

        store.sealInto(t, "agent-client-secret", "secret");

        String stored = t.getMetadata().any().get("agent-client-secret").toString();
        assertThat(stored).startsWith("enc:v2:");
        assertThat(store.isSealed(stored)).isTrue();
        assertThat(store.open(t, "agent-client-secret", stored)).isEqualTo("secret");
    }

    @Test
    void vault_endpoint_metadata_no_longer_points_to_anything() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("legacy");
        t.getMetadata().set("vault-endpoint", "https://vault.example");
        t.getMetadata().set("vault-token", "hvs.x");

        String stored = store.seal(t, "k", "clair");
        assertThat(stored).startsWith("enc:v2:");
        assertThat(store.open(t, "k", stored)).isEqualTo("clair");
    }

    @Test
    void a_legacy_sentinel_is_never_taken_for_a_plaintext_value() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("legacy-without-vault");

        assertThat(store.isSealed(RoutingTenantSecretStore.SENTINEL_TENANT)).isTrue();
        assertThatThrownBy(() -> store.open(t, "k", RoutingTenantSecretStore.SENTINEL_TENANT))
                .isInstanceOf(FeatureDisabledException.class)
                .hasMessageContaining("legacy-vault-sentinel");
        assertThatThrownBy(() -> store.open(t, "k", RoutingTenantSecretStore.SENTINEL_PLATFORM))
                .isInstanceOf(FeatureDisabledException.class);
    }

    @Test
    void an_ordinary_metadata_entry_passes_through_as_is() {
        var store = new RoutingTenantSecretStore(new EncryptedMetadataTenantSecretStore(SALT));
        Tenant t = tenant("energie-demo");

        assertThat(store.isSealed("http://seaweedfs:8333")).isFalse();
        assertThat(store.open(t, "libraries-blob-storage-endpoint", "http://seaweedfs:8333")).isEqualTo("http://seaweedfs:8333");
    }
}

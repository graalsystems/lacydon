// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.jdbc;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The vault's database ↔ domain boundary (ADR 0015): the domain receives clear text, the database never
 * receives clear text, and a PATCH does not leak what the read opened.
 */
class TenantMetadataSecretsTest {

    private final EncryptedMetadataTenantSecretStore store = new EncryptedMetadataTenantSecretStore("0123456789abcdef0123456789abcdef");
    private final TenantMetadataSecrets secrets = new TenantMetadataSecrets(this.store);

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        return t;
    }

    @Test
    void on_read_sealed_values_are_opened_and_marked_the_others_copied() {
        Tenant t = tenant();
        Metadata stored = new Metadata();
        stored.set("libraries-blob-storage-access-secret", this.store.seal(t, "libraries-blob-storage-access-secret", "s3-secret"));
        stored.set("libraries-blob-storage-endpoint", "http://seaweedfs:8333");
        stored.set("vault-endpoint", null);

        Metadata opened = this.secrets.open(t, stored);

        assertThat(opened.any().get("libraries-blob-storage-access-secret")).isEqualTo("s3-secret");
        assertThat(opened.isSecret("libraries-blob-storage-access-secret")).isTrue();
        assertThat(opened.any().get("libraries-blob-storage-endpoint")).isEqualTo("http://seaweedfs:8333");
        assertThat(opened.isSecret("libraries-blob-storage-endpoint")).isFalse();
        assertThat(opened.any()).doesNotContainKey("vault-endpoint");
    }

    @Test
    void on_write_a_marked_key_is_sealed_and_the_domain_object_keeps_its_plaintext() {
        Tenant t = tenant();
        Metadata m = new Metadata();
        this.store.sealInto(t, "agent-client-secret", "secret-agent");   // already sealed + marked
        t.getMetadata().set("proxy-client-secret", "clair-proxy");         // opened by a read...
        t.getMetadata().markSecret("proxy-client-secret");                  // ...so marked
        t.getMetadata().set("name", "Energie");

        Metadata forStorage = this.secrets.forStorage(t, Set.of());

        assertThat(forStorage.any().get("proxy-client-secret").toString()).startsWith("enc:v2:");
        assertThat(this.store.open(t, "proxy-client-secret", forStorage.any().get("proxy-client-secret").toString())).isEqualTo("clair-proxy");
        // already sealed: rewritten as is, not re-encrypted
        assertThat(forStorage.any().get("agent-client-secret")).isEqualTo(t.getMetadata().any().get("agent-client-secret"));
        assertThat(forStorage.any().get("name")).isEqualTo("Energie");
        // the domain keeps its clear text
        assertThat(t.getMetadata().any().get("proxy-client-secret")).isEqualTo("clair-proxy");
        assertThat(m.any()).isEmpty();
    }

    @Test
    void after_a_patch_the_marking_is_lost_but_the_database_still_knows_what_was_sealed() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        // What a JSON round trip returns: clear text, no marking.
        t.getMetadata().set("libraries-blob-storage-access-secret", "s3-secret-rotated");
        assertThat(t.getMetadata().secretKeys()).isEmpty();

        Metadata forStorage = this.secrets.forStorage(t, Set.of("libraries-blob-storage-access-secret"));

        assertThat(forStorage.any().get("libraries-blob-storage-access-secret").toString()).startsWith("enc:v2:");
        assertThat(forStorage.any().values()).noneMatch(v -> "s3-secret-rotated".equals(v));
        // and the object returned after the write is marked, hence redacted by the API
        assertThat(t.getMetadata().isSecret("libraries-blob-storage-access-secret")).isTrue();
    }

    @Test
    void sealedKeys_reads_the_shape_of_values() {
        Tenant t = tenant();
        Metadata stored = new Metadata();
        stored.set("a", this.store.seal(t, "a", "x"));
        stored.set("b", "clair");
        stored.set("c", 42);
        assertThat(this.secrets.sealedKeys(stored)).containsExactly("a");
        assertThat(this.secrets.sealedKeys(null)).isEmpty();
    }

    @Test
    void a_new_key_named_like_a_secret_is_sealed_even_without_marking() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        // What a PATCH "add /metadata/registry-password" brings: clear text, no marking,
        // and the current row does not know it.
        t.getMetadata().set("registry-password", "password");
        t.getMetadata().set("vault-token", "token");
        t.getMetadata().set("custom-blob-storage-access-id", "AKIA");
        t.getMetadata().set("custom-blob-storage-endpoint", "http://s3");

        Metadata forStorage = this.secrets.forStorage(t, Set.of());

        assertThat(forStorage.any().get("registry-password").toString()).startsWith("enc:v2:");
        assertThat(forStorage.any().get("vault-token").toString()).startsWith("enc:v2:");
        assertThat(forStorage.any().get("custom-blob-storage-access-id").toString()).startsWith("enc:v2:");
        assertThat(forStorage.any().get("custom-blob-storage-endpoint")).isEqualTo("http://s3");
        assertThat(t.getMetadata().isSecret("registry-password")).isTrue();
    }

    @Test
    void on_read_a_plaintext_value_named_like_a_secret_is_marked() {
        Tenant t = tenant();
        Metadata stored = new Metadata();
        stored.set("notification-mail-password", "ecrit-before");
        stored.set("notification-mail-host", "smtp");

        Metadata opened = this.secrets.open(t, stored);

        assertThat(opened.isSecret("notification-mail-password")).isTrue();
        assertThat(opened.isSecret("notification-mail-host")).isFalse();
    }
}

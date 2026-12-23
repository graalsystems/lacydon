// SPDX-License-Identifier: Apache-2.0
package graal.systems.core.secrets;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/** The encrypted vault (ADR 0015): what the workstream 11 brief requires to be proven, item by item. */
class EncryptedMetadataTenantSecretStoreTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setMetadata(new Metadata());
        return tenant;
    }

    @Test
    void encrypts_then_decrypts() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String sealed = store.seal(t, "libraries-blob-storage-access-secret", "claire-s3-secret");

        assertThat(sealed).startsWith("enc:v2:").doesNotContain("claire-s3-secret");
        assertThat(store.isSealed(sealed)).isTrue();
        assertThat(store.open(t, "libraries-blob-storage-access-secret", sealed)).isEqualTo("claire-s3-secret");
    }

    @Test
    void a_random_iv_per_value() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String a = store.seal(t, "k", "meme-clair");
        String b = store.seal(t, "k", "meme-clair");
        assertThat(a).isNotEqualTo(b);
        assertThat(store.open(t, "k", a)).isEqualTo("meme-clair");
        assertThat(store.open(t, "k", b)).isEqualTo("meme-clair");
    }

    @Test
    void two_tenants_share_no_ciphertext() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant a = tenant("tenant-a");
        Tenant b = tenant("tenant-b");
        assertThat(store.keyFor(a)).isNotEqualTo(store.keyFor(b));

        String sealedForA = store.seal(a, "k", "clair");
        assertThatThrownBy(() -> store.open(b, "k", sealedForA))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tenant-b")
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY");
    }

    @Test
    void a_different_salt_does_not_decrypt() {
        Tenant t = tenant("energie-demo");
        String sealed = new EncryptedMetadataTenantSecretStore(SALT).seal(t, "k", "clair");
        var another = new EncryptedMetadataTenantSecretStore("fedcba9876543210fedcba9876543210");
        // v2 (ADR 0039): the root is recognized by its id — the error names the unknown root.
        assertThatThrownBy(() -> another.open(t, "k", sealed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("does not know");
        // v1: another root does not decrypt either.
        String v1 = new EncryptedMetadataTenantSecretStore(SALT).sealV1(t, "k", "clair");
        assertThatThrownBy(() -> another.open(t, "k", v1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be decrypted");
    }

    @Test
    void the_value_is_bound_to_its_metadata_key() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String sealed = store.seal(t, "libraries-blob-storage-access-secret", "clair");
        // Copied under another key: refused (AAD).
        assertThatThrownBy(() -> store.open(t, "libraries-blob-storage-access-id", sealed))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void an_unsealed_value_is_returned_as_is() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        assertThat(store.isSealed("http://seaweedfs:8333")).isFalse();
        assertThat(store.open(t, "libraries-blob-storage-endpoint", "http://seaweedfs:8333")).isEqualTo("http://seaweedfs:8333");
        assertThat(store.open(t, "k", null)).isNull();
    }

    @Test
    void a_corrupted_sealed_value_is_refused_cleanly() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        assertThatThrownBy(() -> store.open(t, "k", "enc:v1:not-base64!!"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.open(t, "k", "enc:v1:AAAA"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void an_empty_value_seals_and_opens() {
        // Red before 2026-10-15: IV + tag without ciphertext was taken for a truncated value.
        // Found in CI (DataConnectionContextTest): the empty password of the "trust" PostgreSQL.
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String v2 = store.seal(t, "k", "");
        assertThat(store.open(t, "k", v2)).isEmpty();
        assertThat(store.open(t, "k", store.sealV1(t, "k", ""))).isEmpty();
        assertThat(store.open(t, "k", store.reseal(t, "k", store.sealV1(t, "k", "")))).isEmpty();
        assertThatThrownBy(() -> store.open(tenant("other"), "k", v2)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sealInto_stores_the_value_and_marks_the_key() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        t.setMetadata(null);
        store.sealInto(t, "agent-client-secret", "secret-agent");

        assertThat(t.getMetadata().any().get("agent-client-secret").toString()).startsWith("enc:v2:");
        assertThat(t.getMetadata().isSecret("agent-client-secret")).isTrue();
        assertThat(t.getMetadata().isSecret("other")).isFalse();
        assertThat(t.getMetadata().secretKeys()).containsExactly("agent-client-secret");
    }

    @Test
    void the_marking_counts_in_neither_equals_nor_toString() {
        Metadata a = new Metadata();
        a.set("k", "v");
        Metadata b = new Metadata();
        b.set("k", "v");
        b.markSecret("k");
        assertThat(a).isEqualTo(b);
        assertThat(b.toString()).doesNotContain("secretKeys");
    }

    @Test
    void the_salt_guard_names_the_variable() {
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY is missing");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("  "))
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY is missing");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("<no value>"))
                .hasMessageContaining("sentinel");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("court"))
                .hasMessageContaining("at least 16");
    }

    /** RFC 5869, appendix A, test case 1: the derivation really is HKDF-SHA256, not a home-grown variant. */
    @Test
    void hkdf_sha256_rfc_5869_vector() {
        HexFormat hex = HexFormat.of();
        byte[] ikm = hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = hex.parseHex("000102030405060708090a0b0c");
        byte[] info = hex.parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = EncryptedMetadataTenantSecretStore.hkdfSha256(ikm, salt, info, 42);
        assertThat(hex.formatHex(okm)).isEqualTo(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    }

    @Test
    void the_derived_key_is_256_bits() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        assertThat(store.keyFor(tenant("x"))).hasSize(32);
        assertThat(new String(new byte[0], StandardCharsets.UTF_8)).isEmpty();
    }

    // --- ADR 0039 (2026-10-10): envelope and root rotation -------------------------------------------

    static final String NEW_SALT = "a-brand-new-test-root-0123456789";

    @Test
    void the_v2_format_carries_the_root_identifier_never_the_root() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        String sealed = store.seal(tenant("t"), "k", "clair");
        assertThat(sealed).startsWith("enc:v2:" + store.currentKeyId() + ":").doesNotContain(SALT);
        assertThat(store.currentKeyId()).matches("[0-9a-f]{8}");
        assertThat(store.keyIdOf(sealed)).isEqualTo(store.currentKeyId());
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).currentKeyId()).isNotEqualTo(store.currentKeyId());
    }

    @Test
    void a_previous_root_opens_what_it_sealed_the_current_one_seals_the_rest() {
        Tenant t = tenant("t");
        var old = new EncryptedMetadataTenantSecretStore(SALT);
        String v2 = old.seal(t, "k", "old-v2");
        String v1 = old.sealV1(t, "k", "old-v1");
        var rotating = new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of(SALT));
        assertThat(rotating.open(t, "k", v2)).isEqualTo("old-v2");
        assertThat(rotating.open(t, "k", v1)).isEqualTo("old-v1");
        assertThat(rotating.seal(t, "k", "new")).startsWith("enc:v2:" + rotating.currentKeyId() + ":");
        assertThat(rotating.needsResealing(v2)).isTrue();
        assertThat(rotating.needsResealing(v1)).isTrue();
        assertThat(rotating.needsResealing(rotating.seal(t, "k", "new"))).isFalse();
        assertThat(rotating.needsResealing("not-sealed")).isFalse();
    }

    @Test
    void rotation_rewraps_the_data_key_without_touching_the_ciphertext() {
        Tenant t = tenant("t");
        String v2 = new EncryptedMetadataTenantSecretStore(SALT).seal(t, "k", "donnee");
        var rotating = new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of(SALT));
        String rewrapped = rotating.reseal(t, "k", v2);
        assertThat(rewrapped).startsWith("enc:v2:" + rotating.currentKeyId() + ":");
        // The data ciphertext (last segment) is the SAME: only the envelope changed.
        assertThat(rewrapped.substring(rewrapped.lastIndexOf(':'))).isEqualTo(v2.substring(v2.lastIndexOf(':')));
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", rewrapped)).isEqualTo("donnee");
        assertThat(rotating.reseal(t, "k", rewrapped)).as("already up to date").isEqualTo(rewrapped);
        // v1: resealed as v2 under the new root
        String fromV1 = rotating.reseal(t, "k", new EncryptedMetadataTenantSecretStore(SALT).sealV1(t, "k", "old"));
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", fromV1)).isEqualTo("old");
    }

    @Test
    void without_the_old_root_the_error_names_the_missing_identifier_and_the_variable() {
        Tenant t = tenant("t");
        var old = new EncryptedMetadataTenantSecretStore(SALT);
        String v2 = old.seal(t, "k", "x");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", v2))
                .hasMessageContaining(old.currentKeyId()).hasMessageContaining("GRAAL_SECRETS_PREVIOUS_SALT_KEYS");
    }

    @Test
    void the_envelope_is_bound_to_the_tenant_and_the_data_to_its_key() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        String sealed = store.seal(tenant("a"), "k", "x");
        assertThatThrownBy(() -> store.open(tenant("b"), "k", sealed)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.open(tenant("a"), "other-key", sealed)).isInstanceOf(IllegalStateException.class);
        assertThat(store.seal(tenant("a"), "k", "x")).as("one DEK and one IV per value").isNotEqualTo(sealed);
    }

    @Test
    void an_unusable_previous_root_is_refused() {
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of("court")))
                .hasMessageContaining("GRAAL_SECRETS_PREVIOUS_SALT_KEYS");
    }
}

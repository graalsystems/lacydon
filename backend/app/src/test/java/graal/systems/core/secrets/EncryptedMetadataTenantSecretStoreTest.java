// SPDX-License-Identifier: Apache-2.0
package graal.systems.core.secrets;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;


/** Le coffre chiffre (ADR 0015) : ce que le brief du chantier 11 exige de prouver, point par point. */
class EncryptedMetadataTenantSecretStoreTest {

    private static final String SALT = "0123456789abcdef0123456789abcdef";

    private static Tenant tenant(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        tenant.setMetadata(new Metadata());
        return tenant;
    }

    @Test
    void chiffre_puis_dechiffre() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String sealed = store.seal(t, "libraries-blob-storage-access-secret", "s3-secret-de-claire");

        assertThat(sealed).startsWith("enc:v2:").doesNotContain("s3-secret-de-claire");
        assertThat(store.isSealed(sealed)).isTrue();
        assertThat(store.open(t, "libraries-blob-storage-access-secret", sealed)).isEqualTo("s3-secret-de-claire");
    }

    @Test
    void un_iv_aleatoire_par_valeur() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String a = store.seal(t, "k", "meme-clair");
        String b = store.seal(t, "k", "meme-clair");
        assertThat(a).isNotEqualTo(b);
        assertThat(store.open(t, "k", a)).isEqualTo("meme-clair");
        assertThat(store.open(t, "k", b)).isEqualTo("meme-clair");
    }

    @Test
    void deux_locataires_ne_partagent_pas_de_texte_chiffre() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant a = tenant("locataire-a");
        Tenant b = tenant("locataire-b");
        assertThat(store.keyFor(a)).isNotEqualTo(store.keyFor(b));

        String sealedForA = store.seal(a, "k", "clair");
        assertThatThrownBy(() -> store.open(b, "k", sealedForA))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("locataire-b")
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY");
    }

    @Test
    void un_sel_different_ne_dechiffre_pas() {
        Tenant t = tenant("energie-demo");
        String sealed = new EncryptedMetadataTenantSecretStore(SALT).seal(t, "k", "clair");
        var autre = new EncryptedMetadataTenantSecretStore("fedcba9876543210fedcba9876543210");
        // v2 (ADR 0039) : la racine est reconnue a son identifiant — l'erreur nomme la racine inconnue.
        assertThatThrownBy(() -> autre.open(t, "k", sealed))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ne connait pas");
        // v1 : une autre racine ne dechiffre pas non plus.
        String v1 = new EncryptedMetadataTenantSecretStore(SALT).sealV1(t, "k", "clair");
        assertThatThrownBy(() -> autre.open(t, "k", v1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ne se dechiffre pas");
    }

    @Test
    void la_valeur_est_liee_a_sa_cle_de_metadonnee() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String sealed = store.seal(t, "libraries-blob-storage-access-secret", "clair");
        // Copiee sous une autre cle : refusee (AAD).
        assertThatThrownBy(() -> store.open(t, "libraries-blob-storage-access-id", sealed))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void une_valeur_non_scellee_est_rendue_telle_quelle() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        assertThat(store.isSealed("http://seaweedfs:8333")).isFalse();
        assertThat(store.open(t, "libraries-blob-storage-endpoint", "http://seaweedfs:8333")).isEqualTo("http://seaweedfs:8333");
        assertThat(store.open(t, "k", null)).isNull();
    }

    @Test
    void une_valeur_scellee_corrompue_est_refusee_proprement() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        assertThatThrownBy(() -> store.open(t, "k", "enc:v1:pas-du-base64!!"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.open(t, "k", "enc:v1:AAAA"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void une_valeur_vide_se_scelle_et_s_ouvre() {
        // Rouge avant le 2026-10-15 : IV + etiquette sans chiffre etait pris pour une valeur tronquee.
        // Trouve en CI (DataConnectionContextTest) : le mot de passe vide du PostgreSQL « trust ».
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        String v2 = store.seal(t, "k", "");
        assertThat(store.open(t, "k", v2)).isEmpty();
        assertThat(store.open(t, "k", store.sealV1(t, "k", ""))).isEmpty();
        assertThat(store.open(t, "k", store.reseal(t, "k", store.sealV1(t, "k", "")))).isEmpty();
        assertThatThrownBy(() -> store.open(tenant("autre"), "k", v2)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void sealInto_range_la_valeur_et_marque_la_cle() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        Tenant t = tenant("energie-demo");
        t.setMetadata(null);
        store.sealInto(t, "agent-client-secret", "secret-agent");

        assertThat(t.getMetadata().any().get("agent-client-secret").toString()).startsWith("enc:v2:");
        assertThat(t.getMetadata().isSecret("agent-client-secret")).isTrue();
        assertThat(t.getMetadata().isSecret("autre")).isFalse();
        assertThat(t.getMetadata().secretKeys()).containsExactly("agent-client-secret");
    }

    @Test
    void le_marquage_ne_compte_ni_dans_equals_ni_dans_toString() {
        Metadata a = new Metadata();
        a.set("k", "v");
        Metadata b = new Metadata();
        b.set("k", "v");
        b.markSecret("k");
        assertThat(a).isEqualTo(b);
        assertThat(b.toString()).doesNotContain("secretKeys");
    }

    @Test
    void la_garde_du_sel_nomme_la_variable() {
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY est absent");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("  "))
                .hasMessageContaining("GRAAL_SECRETS_SALT_KEY est absent");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("<no value>"))
                .hasMessageContaining("sentinelle");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore("court"))
                .hasMessageContaining("au moins 16");
    }

    /** RFC 5869, annexe A, cas de test 1 : la derivation est bien HKDF-SHA256, pas une variante maison. */
    @Test
    void hkdf_sha256_vecteur_rfc_5869() {
        HexFormat hex = HexFormat.of();
        byte[] ikm = hex.parseHex("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b");
        byte[] salt = hex.parseHex("000102030405060708090a0b0c");
        byte[] info = hex.parseHex("f0f1f2f3f4f5f6f7f8f9");
        byte[] okm = EncryptedMetadataTenantSecretStore.hkdfSha256(ikm, salt, info, 42);
        assertThat(hex.formatHex(okm)).isEqualTo(
                "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865");
    }

    @Test
    void la_cle_derivee_fait_256_bits() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        assertThat(store.keyFor(tenant("x"))).hasSize(32);
        assertThat(new String(new byte[0], StandardCharsets.UTF_8)).isEmpty();
    }

    // --- ADR 0039 (2026-10-10) : enveloppe et rotation de la racine ---------------------------------

    static final String NEW_SALT = "une-toute-nouvelle-racine-de-test-0123456789";

    @Test
    void le_format_v2_porte_l_identifiant_de_la_racine_jamais_la_racine() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        String sealed = store.seal(tenant("t"), "k", "clair");
        assertThat(sealed).startsWith("enc:v2:" + store.currentKeyId() + ":").doesNotContain(SALT);
        assertThat(store.currentKeyId()).matches("[0-9a-f]{8}");
        assertThat(store.keyIdOf(sealed)).isEqualTo(store.currentKeyId());
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).currentKeyId()).isNotEqualTo(store.currentKeyId());
    }

    @Test
    void une_racine_precedente_ouvre_ce_qu_elle_a_scelle_la_courante_scelle_le_reste() {
        Tenant t = tenant("t");
        var old = new EncryptedMetadataTenantSecretStore(SALT);
        String v2 = old.seal(t, "k", "ancien-v2");
        String v1 = old.sealV1(t, "k", "ancien-v1");
        var rotating = new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of(SALT));
        assertThat(rotating.open(t, "k", v2)).isEqualTo("ancien-v2");
        assertThat(rotating.open(t, "k", v1)).isEqualTo("ancien-v1");
        assertThat(rotating.seal(t, "k", "neuf")).startsWith("enc:v2:" + rotating.currentKeyId() + ":");
        assertThat(rotating.needsResealing(v2)).isTrue();
        assertThat(rotating.needsResealing(v1)).isTrue();
        assertThat(rotating.needsResealing(rotating.seal(t, "k", "neuf"))).isFalse();
        assertThat(rotating.needsResealing("pas-scelle")).isFalse();
    }

    @Test
    void la_rotation_re_enveloppe_la_cle_de_donnees_sans_toucher_au_chiffre() {
        Tenant t = tenant("t");
        String v2 = new EncryptedMetadataTenantSecretStore(SALT).seal(t, "k", "donnee");
        var rotating = new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of(SALT));
        String rewrapped = rotating.reseal(t, "k", v2);
        assertThat(rewrapped).startsWith("enc:v2:" + rotating.currentKeyId() + ":");
        // Le chiffre de la donnee (dernier segment) est le MEME : seule l'enveloppe a change.
        assertThat(rewrapped.substring(rewrapped.lastIndexOf(':'))).isEqualTo(v2.substring(v2.lastIndexOf(':')));
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", rewrapped)).isEqualTo("donnee");
        assertThat(rotating.reseal(t, "k", rewrapped)).as("deja a jour").isEqualTo(rewrapped);
        // v1 : rescelle en v2 sous la nouvelle racine
        String fromV1 = rotating.reseal(t, "k", new EncryptedMetadataTenantSecretStore(SALT).sealV1(t, "k", "vieux"));
        assertThat(new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", fromV1)).isEqualTo("vieux");
    }

    @Test
    void sans_l_ancienne_racine_l_erreur_nomme_l_identifiant_manquant_et_la_variable() {
        Tenant t = tenant("t");
        var old = new EncryptedMetadataTenantSecretStore(SALT);
        String v2 = old.seal(t, "k", "x");
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(NEW_SALT).open(t, "k", v2))
                .hasMessageContaining(old.currentKeyId()).hasMessageContaining("GRAAL_SECRETS_PREVIOUS_SALT_KEYS");
    }

    @Test
    void l_enveloppe_est_liee_au_locataire_et_la_donnee_a_sa_cle() {
        var store = new EncryptedMetadataTenantSecretStore(SALT);
        String sealed = store.seal(tenant("a"), "k", "x");
        assertThatThrownBy(() -> store.open(tenant("b"), "k", sealed)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.open(tenant("a"), "autre-cle", sealed)).isInstanceOf(IllegalStateException.class);
        assertThat(store.seal(tenant("a"), "k", "x")).as("une DEK et un IV par valeur").isNotEqualTo(sealed);
    }

    @Test
    void une_racine_precedente_inutilisable_est_refusee() {
        assertThatThrownBy(() -> new EncryptedMetadataTenantSecretStore(NEW_SALT, java.util.List.of("court")))
                .hasMessageContaining("GRAAL_SECRETS_PREVIOUS_SALT_KEYS");
    }
}

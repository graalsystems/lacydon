// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.jdbc;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La frontiere base ↔ domaine du coffre (ADR 0015) : le domaine recoit du clair, la base ne recoit
 * jamais de clair, et un PATCH ne fait pas fuir ce que la lecture a ouvert.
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
    void a_la_lecture_les_valeurs_scellees_sont_ouvertes_et_marquees_les_autres_copiees() {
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
    void a_l_ecriture_une_cle_marquee_est_scellee_et_l_objet_du_domaine_garde_son_clair() {
        Tenant t = tenant();
        Metadata m = new Metadata();
        this.store.sealInto(t, "agent-client-secret", "secret-agent");   // deja scelle + marque
        t.getMetadata().set("proxy-client-secret", "clair-proxy");         // ouvert par une lecture...
        t.getMetadata().markSecret("proxy-client-secret");                  // ...donc marque
        t.getMetadata().set("name", "Energie");

        Metadata forStorage = this.secrets.forStorage(t, Set.of());

        assertThat(forStorage.any().get("proxy-client-secret").toString()).startsWith("enc:v2:");
        assertThat(this.store.open(t, "proxy-client-secret", forStorage.any().get("proxy-client-secret").toString())).isEqualTo("clair-proxy");
        // deja scelle : reecrit tel quel, pas re-chiffre
        assertThat(forStorage.any().get("agent-client-secret")).isEqualTo(t.getMetadata().any().get("agent-client-secret"));
        assertThat(forStorage.any().get("name")).isEqualTo("Energie");
        // le domaine garde son clair
        assertThat(t.getMetadata().any().get("proxy-client-secret")).isEqualTo("clair-proxy");
        assertThat(m.any()).isEmpty();
    }

    @Test
    void apres_un_patch_le_marquage_est_perdu_mais_la_base_sait_encore_ce_qui_etait_scelle() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        // Ce que rend un aller-retour JSON : du clair, aucun marquage.
        t.getMetadata().set("libraries-blob-storage-access-secret", "s3-secret-tourne");
        assertThat(t.getMetadata().secretKeys()).isEmpty();

        Metadata forStorage = this.secrets.forStorage(t, Set.of("libraries-blob-storage-access-secret"));

        assertThat(forStorage.any().get("libraries-blob-storage-access-secret").toString()).startsWith("enc:v2:");
        assertThat(forStorage.any().values()).noneMatch(v -> "s3-secret-tourne".equals(v));
        // et l'objet rendu apres l'ecriture est marque, donc caviarde par l'API
        assertThat(t.getMetadata().isSecret("libraries-blob-storage-access-secret")).isTrue();
    }

    @Test
    void sealedKeys_lit_la_forme_des_valeurs() {
        Tenant t = tenant();
        Metadata stored = new Metadata();
        stored.set("a", this.store.seal(t, "a", "x"));
        stored.set("b", "clair");
        stored.set("c", 42);
        assertThat(this.secrets.sealedKeys(stored)).containsExactly("a");
        assertThat(this.secrets.sealedKeys(null)).isEmpty();
    }

    @Test
    void une_cle_nouvelle_nommee_comme_un_secret_est_scellee_meme_sans_marquage() {
        Tenant t = tenant();
        t.setMetadata(new Metadata());
        // Ce qu'apporte un PATCH « add /metadata/registry-password » : du clair, aucun marquage,
        // et la ligne courante ne la connait pas.
        t.getMetadata().set("registry-password", "mot-de-passe");
        t.getMetadata().set("vault-token", "jeton");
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
    void a_la_lecture_une_valeur_en_clair_nommee_comme_un_secret_est_marquee() {
        Tenant t = tenant();
        Metadata stored = new Metadata();
        stored.set("notification-mail-password", "ecrit-avant");
        stored.set("notification-mail-host", "smtp");

        Metadata opened = this.secrets.open(t, stored);

        assertThat(opened.isSecret("notification-mail-password")).isTrue();
        assertThat(opened.isSecret("notification-mail-host")).isFalse();
    }
}

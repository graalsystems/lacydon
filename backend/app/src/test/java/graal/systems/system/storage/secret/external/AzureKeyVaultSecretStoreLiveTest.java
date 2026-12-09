// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.storage.secret.external;

import graal.systems.core.BadGatewayException;
import graal.systems.core.InternalException;
import graal.systems.system.SecretStoreConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * La preuve RÉELLE d'Azure Key Vault (ADR 0095) : le chemin de production de l'adaptateur (SDK, client HTTP du JDK,
 * service principal) contre un vrai coffre. SAUTÉE sans {@code GRAAL_TEST_AZURE_KV_URL} — la CI n'a ni coffre ni
 * identifiants ; jouée à la main, les variables lues d'un fichier 600 hors du dépôt :
 *
 * <pre>
 *   GRAAL_TEST_AZURE_KV_URL=https://&lt;coffre&gt;.vault.azure.net GRAAL_TEST_AZURE_TENANT_ID=… GRAAL_TEST_AZURE_CLIENT_ID=…
 *   GRAAL_TEST_AZURE_CLIENT_SECRET=… ./mvnw -o test -Dtest=AzureKeyVaultSecretStoreLiveTest
 * </pre>
 *
 * Le principal n'a que le rôle « Key Vault Secrets Officer » sur ce coffre. Les valeurs écrites sont supprimées
 * (suppression douce, rétention du coffre) ; la sonde {@code <préfixe>-check} reste.
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_AZURE_KV_URL", matches = "https://.+")
class AzureKeyVaultSecretStoreLiveTest {

    static SecretStoreConnection connection(String secret, String prefix) {
        return new SecretStoreConnection("azure-key-vault", "preuve-adr-0095",
                Map.of("vault_url", System.getenv("GRAAL_TEST_AZURE_KV_URL"),
                        "tenant_id", System.getenv("GRAAL_TEST_AZURE_TENANT_ID"),
                        "client_id", System.getenv("GRAAL_TEST_AZURE_CLIENT_ID"),
                        "name_prefix", prefix),
                Map.of("client_secret", secret));
    }

    @Test
    @DisplayName("vrai coffre : vérifier, écrire, relire, remplacer, supprimer ; un faux secret de principal → SECRET_STORE_DENIED")
    void realVault() {
        AzureKeyVaultSecretStoreAdapter adapter = new AzureKeyVaultSecretStoreAdapter();
        String prefix = "preuve-" + UUID.randomUUID().toString().substring(0, 8);
        SecretStoreConnection c = connection(System.getenv("GRAAL_TEST_AZURE_CLIENT_SECRET"), prefix);
        adapter.validate(c);

        adapter.check(c).block();
        String ref = adapter.write(c, "secret-1", "valeur-de-preuve-1").block();
        assertThat(ref).isEqualTo(prefix + "-secret-1");
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-de-preuve-1");
        adapter.write(c, "secret-1", "valeur-de-preuve-2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("valeur-de-preuve-2");
        adapter.delete(c, ref).block();
        assertThatThrownBy(() -> adapter.read(c, ref).block())
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("SECRET_STORE_VALUE_MISSING"));

        SecretStoreConnection wrong = connection("pas-le-bon-secret-" + UUID.randomUUID(), prefix);
        assertThatThrownBy(() -> adapter.read(wrong, ref).block())
                .isInstanceOf(BadGatewayException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode())
                        .as(((InternalException) e).getError().getMessage()).isEqualTo("SECRET_STORE_DENIED"))
                .hasMessageNotContaining("pas-le-bon-secret");
    }
}

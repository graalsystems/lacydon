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
 * The REAL proof of Azure Key Vault (ADR 0095): the adapter's production path (SDK, JDK HTTP client,
 * service principal) against a real vault. SKIPPED without {@code GRAAL_TEST_AZURE_KV_URL} — CI has neither vault nor
 * credentials; run by hand, the variables read from a 600 file outside the repository:
 *
 * <pre>
 *   GRAAL_TEST_AZURE_KV_URL=https://&lt;vault&gt;.vault.azure.net GRAAL_TEST_AZURE_TENANT_ID=… GRAAL_TEST_AZURE_CLIENT_ID=…
 *   GRAAL_TEST_AZURE_CLIENT_SECRET=… ./mvnw -o test -Dtest=AzureKeyVaultSecretStoreLiveTest
 * </pre>
 *
 * The principal only has the "Key Vault Secrets Officer" role on this vault. The written values are deleted
 * (soft delete, vault retention); the {@code <prefix>-check} probe remains.
 */
@EnabledIfEnvironmentVariable(named = "GRAAL_TEST_AZURE_KV_URL", matches = "https://.+")
class AzureKeyVaultSecretStoreLiveTest {

    static SecretStoreConnection connection(String secret, String prefix) {
        return new SecretStoreConnection("azure-key-vault", "proof-adr-0095",
                Map.of("vault_url", System.getenv("GRAAL_TEST_AZURE_KV_URL"),
                        "tenant_id", System.getenv("GRAAL_TEST_AZURE_TENANT_ID"),
                        "client_id", System.getenv("GRAAL_TEST_AZURE_CLIENT_ID"),
                        "name_prefix", prefix),
                Map.of("client_secret", secret));
    }

    @Test
    @DisplayName("real vault: verify, write, read back, replace, delete; a wrong principal secret → SECRET_STORE_DENIED")
    void realVault() {
        AzureKeyVaultSecretStoreAdapter adapter = new AzureKeyVaultSecretStoreAdapter();
        String prefix = "proof-" + UUID.randomUUID().toString().substring(0, 8);
        SecretStoreConnection c = connection(System.getenv("GRAAL_TEST_AZURE_CLIENT_SECRET"), prefix);
        adapter.validate(c);

        adapter.check(c).block();
        String ref = adapter.write(c, "secret-1", "proof-value-1").block();
        assertThat(ref).isEqualTo(prefix + "-secret-1");
        assertThat(adapter.read(c, ref).block()).isEqualTo("proof-value-1");
        adapter.write(c, "secret-1", "proof-value-2").block();
        assertThat(adapter.read(c, ref).block()).isEqualTo("proof-value-2");
        adapter.delete(c, ref).block();
        assertThatThrownBy(() -> adapter.read(c, ref).block())
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("SECRET_STORE_VALUE_MISSING"));

        SecretStoreConnection wrong = connection("not-the-right-secret-" + UUID.randomUUID(), prefix);
        assertThatThrownBy(() -> adapter.read(wrong, ref).block())
                .isInstanceOf(BadGatewayException.class)
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode())
                        .as(((InternalException) e).getError().getMessage()).isEqualTo("SECRET_STORE_DENIED"))
                .hasMessageNotContaining("not-the-right-secret");
    }
}

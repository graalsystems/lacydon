package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.adapter.SigningKeyRepositoryAdapter.StoredSigningKey;
import graal.systems.core.Tenant;
import graal.systems.core.adapter.TenantSecretStore;
import graal.systems.core.secrets.EncryptedMetadataTenantSecretStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The generated key that signs invoices, with the real vault: whose value it is, and what an earlier version left. */
class InvoiceSigningKeysTest {

    private final TestSigning.MemoryRepository repository = new TestSigning.MemoryRepository();
    private final TenantSecretStore vault = new EncryptedMetadataTenantSecretStore("root-of-the-vault-of-this-test");

    /** A platform that starts: nothing is kept in memory from the one before. */
    private InvoiceSigningKeys platform() {
        return new InvoiceSigningKeys(this.repository, this.vault, new BillingProperties());
    }

    private static Tenant organization(String id) {
        Tenant tenant = new Tenant();
        tenant.setId(id);
        return tenant;
    }

    private StoredSigningKey stored() {
        return this.repository.keys.get("default");
    }

    /** The key as the versions up to 0.2.2 kept it. */
    private StoredSigningKey sealedByAnEarlierVersion() {
        platform().current().block();
        String clear = this.vault.open(organization(InvoiceSigningKeys.SEALING_CONTEXT), "signing-key:default", stored().sealedPrivateKey());
        StoredSigningKey earlier = new StoredSigningKey("default", stored().certificatePem(),
                this.vault.seal(organization("graal-billing-signing"), "signing-key:default", clear));
        this.repository.keys.put("default", earlier);
        return earlier;
    }

    @Test
    @DisplayName("no organization opens the key, whatever its identifier: PostgreSQL holds the name of its context in no text")
    void noOrganizationOpensIt() {
        platform().current().block();
        assertThat(InvoiceSigningKeys.SEALING_CONTEXT).contains("\0");
        assertThatThrownBy(() -> this.vault.open(organization("graal-billing-signing"), "signing-key:default", stored().sealedPrivateKey()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("the key of an earlier version leaves the name an organization could take, and stays the same key")
    void theKeyOfAnEarlierVersion() {
        StoredSigningKey earlier = sealedByAnEarlierVersion();
        InvoiceSigningKeys.SigningKey before = platform().current().block();
        this.repository.keys.put("default", earlier);

        assertThat(platform().leaveFormerContext().block()).isNotNull();
        assertThat(stored().certificatePem()).isEqualTo(earlier.certificatePem());
        assertThatThrownBy(() -> this.vault.open(organization("graal-billing-signing"), "signing-key:default", stored().sealedPrivateKey()))
                .isInstanceOf(IllegalStateException.class);
        InvoiceSigningKeys.SigningKey after = platform().current().block();
        assertThat(after.privateKey()).isEqualTo(before.privateKey());
        assertThat(after.certificate()).isEqualTo(before.certificate());

        StoredSigningKey written = stored();
        assertThat(platform().leaveFormerContext().block()).as("once").isNull();
        assertThat(stored()).isEqualTo(written);
    }

    @Test
    @DisplayName("an invoice issued before the startup step does it too")
    void theFirstUseDoesIt() {
        StoredSigningKey earlier = sealedByAnEarlierVersion();
        assertThat(platform().current().block()).isNotNull();
        assertThat(stored().sealedPrivateKey()).isNotEqualTo(earlier.sealedPrivateKey());
        assertThatThrownBy(() -> this.vault.open(organization("graal-billing-signing"), "signing-key:default", stored().sealedPrivateKey()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("a key that neither context opens is left as it is, and the refusal says why in printable text")
    void aKeyThatDoesNotOpen() {
        platform().current().block();
        StoredSigningKey foreign = new StoredSigningKey("default", stored().certificatePem(),
                this.vault.seal(organization("another-one"), "signing-key:default", "xxxxxxxx"));
        this.repository.keys.put("default", foreign);
        assertThat(platform().leaveFormerContext().block()).isNull();
        assertThatThrownBy(() -> platform().current().block()).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be decrypted").satisfies(e -> assertThat(e.getMessage()).doesNotContain("\0"));
        assertThat(stored()).isEqualTo(foreign);
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.api;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Aucun secret ne sort par l'API (ADR 0015), et l'objet du domaine reste intact. */
class TenantResponsesTest {

    @Test
    void les_cles_marquees_secretes_sont_masquees_les_autres_rendues() {
        Tenant t = new Tenant();
        t.setId("energie-demo");
        t.setRealm("energie-demo-1234");
        t.setMetadata(new Metadata());
        t.getMetadata().set("libraries-blob-storage-access-secret", "s3-secret");
        t.getMetadata().markSecret("libraries-blob-storage-access-secret");
        t.getMetadata().set("libraries-blob-storage-bucket", "energie-demo-libraries");

        Tenant out = TenantResponses.redacted(t);

        assertThat(out).isNotSameAs(t);
        assertThat(out.getId()).isEqualTo("energie-demo");
        assertThat(out.getRealm()).isEqualTo("energie-demo-1234");
        assertThat(out.getMetadata().any().get("libraries-blob-storage-access-secret")).isEqualTo("***");
        assertThat(out.getMetadata().any().get("libraries-blob-storage-bucket")).isEqualTo("energie-demo-libraries");
        // le domaine garde son clair
        assertThat(t.getMetadata().any().get("libraries-blob-storage-access-secret")).isEqualTo("s3-secret");
    }

    @Test
    void sans_secret_l_objet_est_rendu_tel_quel() {
        Tenant t = new Tenant();
        t.setId("graal-admin");
        assertThat(TenantResponses.redacted(t)).isSameAs(t);
        t.setMetadata(new Metadata());
        t.getMetadata().set("k", "v");
        assertThat(TenantResponses.redacted(t)).isSameAs(t);
        assertThat(TenantResponses.redacted(null)).isNull();
    }
}

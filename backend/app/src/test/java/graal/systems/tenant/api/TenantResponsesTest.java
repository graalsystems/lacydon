// SPDX-License-Identifier: Apache-2.0
package graal.systems.tenant.api;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** No secret leaves through the API (ADR 0015), and the domain object stays intact. */
class TenantResponsesTest {

    @Test
    void keys_marked_secret_are_masked_the_others_returned() {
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
        // the domain keeps its clear text
        assertThat(t.getMetadata().any().get("libraries-blob-storage-access-secret")).isEqualTo("s3-secret");
    }

    @Test
    void without_secret_the_object_is_returned_as_is() {
        Tenant t = new Tenant();
        t.setId("graal-admin");
        assertThat(TenantResponses.redacted(t)).isSameAs(t);
        t.setMetadata(new Metadata());
        t.getMetadata().set("k", "v");
        assertThat(TenantResponses.redacted(t)).isSameAs(t);
        assertThat(TenantResponses.redacted(null)).isNull();
    }
}

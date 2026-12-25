package graal.systems.app.context;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

/** ADR 0133: the endpoint of the engines exists in the REAL application, behind its real security chain. */
class LakeDecisionRouteContextTest extends FullContextTest {

    private static final String QUESTION = """
            {"input":{"context":{"identity":{"user":"lake~user~u1","groups":[]},"properties":{"graal.key":"not-the-key"}},
            "action":{"operation":"ExecuteQuery"}}}""";

    private int status(String body, String header) {
        var request = this.client.post().uri("/api/v1/lake-decisions/" + FullContext.TENANT_A + "/nowhere/allow")
                .contentType(MediaType.APPLICATION_JSON);
        if (header != null) {
            request.header(header, "203.0.113.9");
        }
        return request.bodyValue(body).exchange().returnResult(String.class).getStatus().value();
    }

    @Test
    @DisplayName("no token is asked, the key is: a wrong one is refused by the endpoint itself")
    void theKeyIsTheProof() {
        FullContext.seedTwoTenants();

        org.assertj.core.api.Assertions.assertThat(status(QUESTION, null)).isEqualTo(403);
        org.assertj.core.api.Assertions.assertThat(status("not json", null)).isEqualTo(400);
        // Through the ingress, it does not exist.
        org.assertj.core.api.Assertions.assertThat(status(QUESTION, "X-Real-IP")).isEqualTo(404);
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.billing.api;

import graal.systems.app.testing.TestAuthentication;
import graal.systems.billing.ApiConfiguration;
import graal.systems.core.Tenant;
import graal.systems.core.Usage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

/**
 * Dette 19 : {@code GET /usages?for=job|jobrun} répondait 500 (« Unexpected value ») ; une date
 * {@code from}/{@code to} illisible aussi (DateTimeParseException). Désormais : job et jobrun servis
 * par les dimensions des usages (job_id, run_id), et un paramètre invalide → 400 nommé.
 */
@AutoConfigureWebTestClient
@Import(TestAuthentication.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
class UsageHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    private final Tenant tenant = new Tenant();

    @BeforeEach
    void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.usageManagerInputPort, this.instantFactory);
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
        Mockito.when(this.instantFactory.now()).thenReturn(Instant.parse("2026-10-02T12:00:00Z"));
    }

    @Test
    @DisplayName("for=job → les usages du job (dimension job_id), plus 500")
    void usagesOfAJob() {
        Mockito.when(this.usageManagerInputPort.findUsages(Mockito.eq(this.tenant), Mockito.any(), Mockito.any(), Mockito.eq(Map.of("job_id", "j1"))))
                .thenReturn(Flux.just(new Usage()));
        this.webTestClient.get().uri(Constants.V1 + "/usages?for=job&job=j1").accept(Constants.DATA_USAGE).exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
    }

    @Test
    @DisplayName("for=jobrun → les usages du run (dimensions job_id et run_id)")
    void usagesOfARun() {
        Mockito.when(this.usageManagerInputPort.findUsages(Mockito.eq(this.tenant), Mockito.any(), Mockito.any(), Mockito.eq(Map.of("job_id", "j1", "run_id", "r1"))))
                .thenReturn(Flux.empty());
        this.webTestClient.get().uri(Constants.V1 + "/usages?for=jobrun&job=j1&jobrun=r1").accept(Constants.DATA_USAGE).exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("une dimension inconnue → 400 WRONG_TYPE_PARAMETER, plus 500")
    void unknownDimension() {
        this.webTestClient.get().uri(Constants.V1 + "/usages?for=galaxie").accept(Constants.DATA_USAGE).exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
    }

    @Test
    @DisplayName("une date illisible → 400 WRONG_TYPE_PARAMETER, plus 500")
    void unreadableDate() {
        this.webTestClient.get().uri(Constants.V1 + "/usages?from=hier").accept(Constants.DATA_USAGE).exchange()
                .expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("WRONG_TYPE_PARAMETER");
    }
}

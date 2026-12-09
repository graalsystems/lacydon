// SPDX-License-Identifier: Apache-2.0
package graal.systems.rest;

import graal.systems.core.SharedErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.function.server.HandlerStrategies;
import org.springframework.web.reactive.function.server.ServerRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** Dette 13 : un refus de droit n'est plus un 400. */
class RefusalStatusTest {

    private static ServerRequest request(String authorization) {
        MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get("/api/v1/projects/p");
        if (authorization != null) {
            builder.header(HttpHeaders.AUTHORIZATION, authorization);
        }
        return ServerRequest.create(MockServerWebExchange.from(builder.build()), HandlerStrategies.withDefaults().messageReaders());
    }

    @Test
    @DisplayName("UNAUTHORIZED authentifié → 403 ; sans en-tête Authorization → 401 ; tout autre code → 400")
    void statuses() {
        assertThat(RefusalStatus.of(SharedErrorCodes.UNAUTHORIZED.wrapAsException("/project/read"), request("Bearer x"))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(RefusalStatus.of(SharedErrorCodes.G_UNAUTHORIZED.wrapAsException(), request("Signature x"))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(RefusalStatus.of(SharedErrorCodes.UNAUTHORIZED.wrapAsException("x"), request(null))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(RefusalStatus.of(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("for", "x", "y"), request("Bearer x"))).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("un refus de politique (garde-fous de calcul d'un agent) → 403 avec son code nommé, jamais 400")
    void policyRefusalIsForbidden() {
        var error = new graal.systems.core.Error();
        error.setCode("AGENT_INSTANCE_TYPE_NOT_ALLOWED");
        error.setMessage("The policy of this agent does not allow instance type gpu");
        assertThat(RefusalStatus.of(new graal.systems.core.ForbiddenException(error), request("Bearer x"))).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(RefusalStatus.of(new graal.systems.core.ForbiddenException(error), request(null))).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("dette 29 : une écriture qui n'a touché aucune ligne → 404, avec le *_NOT_FOUND de la ressource")
    void nothingWrittenIsNotFound() {
        var error = graal.systems.system.StandardErrorCodes.PROJECT_NOT_FOUND.getError("p");
        var response = RefusalStatus.response(new graal.systems.core.NothingWrittenException(error), request("Bearer x")).build().block();
        assertThat(response.statusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(RefusalStatus.of(graal.systems.system.StandardErrorCodes.PROJECT_NOT_FOUND.wrapAsException("p"), request("Bearer x")))
                .as("le même code levé ailleurs garde son 400 historique").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("2026-10-30 : un moteur SQL dédié qui démarre → 503 DATAWAREHOUSE_STARTING avec Retry-After ; le 503 d'un service sans délai n'en porte pas")
    void startingIs503WithRetryAfter() {
        var error = graal.systems.system.StandardErrorCodes.DATAWAREHOUSE_STARTING.getError("dw-1", 10);
        var response = RefusalStatus.response(new graal.systems.core.ServiceUnavailableException(error, 10), request("Bearer x")).build().block();
        assertThat(response.statusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.headers().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("10");
        assertThat(error.getCode()).isEqualTo("DATAWAREHOUSE_STARTING");
        var plain = RefusalStatus.response(new graal.systems.core.ServiceUnavailableException("lowcode"), request("Bearer x")).build().block();
        assertThat(plain.statusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(plain.headers().getFirst(HttpHeaders.RETRY_AFTER)).isNull();
    }

    @Test
    @DisplayName("un 401 porte WWW-Authenticate: Bearer")
    void unauthorizedCarriesTheChallenge() {
        var response = RefusalStatus.response(SharedErrorCodes.UNAUTHORIZED.wrapAsException("x"), request(null)).build().block();
        assertThat(response.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.headers().getFirst(HttpHeaders.WWW_AUTHENTICATE)).isEqualTo("Bearer");
    }

    @Test
    @DisplayName("lot L2 : un refus d'état (workflow_concurrency, workflow_run_not_finished) → 409, avec le code nommé dans le corps")
    void conflictIs409() {
        var concurrency = graal.systems.system.StandardErrorCodes.WORKFLOW_CONCURRENCY.conflict("wf-1", 2L, 2);
        assertThat(RefusalStatus.of(concurrency, request("Bearer x"))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(concurrency.getError().getCode()).isEqualTo("workflow_concurrency");
        var notFinished = graal.systems.system.StandardErrorCodes.WORKFLOW_RUN_NOT_FINISHED.conflict("wr-1", "running");
        assertThat(RefusalStatus.of(notFinished, request("Bearer x"))).isEqualTo(HttpStatus.CONFLICT);
        assertThat(notFinished.getError().getCode()).isEqualTo("workflow_run_not_finished");
        assertThat(RefusalStatus.response(concurrency, request("Bearer x")).build().block().statusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}

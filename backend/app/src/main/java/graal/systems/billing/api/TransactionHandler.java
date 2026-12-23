package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.port.TransactionManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.Views;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class TransactionHandler {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final TransactionManagerInputPort transactionManagerInputPort;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    public Mono<ServerResponse> createTransaction(ServerRequest request) {
        String invoiceId = request.queryParam("invoiceId").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("invoiceId"));
        String paymentMethodId = request.queryParam("paymentMethodId").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("paymentMethodId"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.transactionManagerInputPort.createTransactionForInvoicePayment(tenant, invoiceId, null, paymentMethodId)
                                .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                        .contentType(Constants.DATA_TRANSACTION)
                                        .bodyValue(m))
                );
    }

    public Mono<ServerResponse> findTransactions(ServerRequest request) {
        Optional<String> status = request.queryParam("status");
        Pageable pageRequest = PageUtils.getPageable(request);
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.transactionManagerInputPort.findTransactions(tenant, pageRequest, status)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_TRANSACTION)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                        ));
    }

    public Mono<ServerResponse> findTransactionByTransactionId(ServerRequest request) {
        String transactionById = request.pathVariable("transaction_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.transactionManagerInputPort.findTransactionById(tenant, transactionById)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_TRANSACTION)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.TRANSACTION_NOT_FOUND.getError(transactionById))
                                        )));
    }

    /**
     * {@code PATCH /transactions/{id}} ({@code updateTransaction}, L01 2026-10-10): the platform
     * administrator manually settles a received bank transfer or a presented direct debit. Permission BEFORE the
     * body
     * ({@code RightBeforeValidationTest}); only {@code replace /status} ({@code succeeded} or
     * {@code failed}) is accepted, 400 {@code INVALID_PATCH} otherwise.
     */
    public Mono<ServerResponse> updateTransaction(ServerRequest request) {
        String transactionId = request.pathVariable("transaction_id");
        return isAdmin()
                .flatMap(isAdmin -> isAdmin ? this.tenantWebArgumentResolver.getTenant(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(tenant -> request.bodyToMono(tools.jackson.databind.JsonNode.class)
                        .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("patch")))
                        .map(TransactionHandler::settlementStatus)
                        .flatMap(status -> this.transactionManagerInputPort.settleTransaction(tenant, transactionId, status))
                        .flatMap(m -> ServerResponse.ok()
                                .contentType(Constants.DATA_TRANSACTION)
                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                .bodyValue(m))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.TRANSACTION_NOT_FOUND.getError(transactionId))));
    }

    /** The status from a JSON Patch {@code [{"op":"replace","path":"/status","value":"succeeded"}]}. */
    static String settlementStatus(tools.jackson.databind.JsonNode patch) {
        if (patch == null || !patch.isArray() || patch.size() != 1) {
            throw graal.systems.core.SharedErrorCodes.INVALID_PATCH.wrapAsException("one replace of /status expected");
        }
        tools.jackson.databind.JsonNode op = patch.get(0);
        String kind = op.path("op").isString() ? op.path("op").asString() : "";
        String path = op.path("path").isString() ? op.path("path").asString() : "";
        tools.jackson.databind.JsonNode value = op.get("value");
        if (!"replace".equals(kind) || !"/status".equals(path) || value == null || !value.isString()) {
            throw graal.systems.core.SharedErrorCodes.INVALID_PATCH.wrapAsException("only replace /status is accepted");
        }
        return value.asString();
    }
}

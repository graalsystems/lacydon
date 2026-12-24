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

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.port.PaymentMethodManagerInputPort;
import graal.systems.core.PaymentMethod;
import graal.systems.core.Views;
import graal.systems.rest.JsonUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class PaymentMethodHandler {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final ObjectMapper objectMapper;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final PaymentMethodManagerInputPort paymentMethodManagerInputPort;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    public Mono<ServerResponse> findFavoriteOrRandomValidPaymentMethod(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.paymentMethodManagerInputPort.findFavoriteOrRandomValidPaymentMethod(tenant)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_PAYMENT_METHOD)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                        ));
    }

    public Mono<ServerResponse> findPaymentMethods(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.paymentMethodManagerInputPort.findPaymentMethods(tenant)
                                        .collectList()
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_PAYMENT_METHOD)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                        ));
    }

    /**
     * {@code id} or {@code status} if an operation of the patch targets them ({@code path} or {@code from}, the root
     * {@code ""} included: replacing the whole document would target them too); otherwise {@code null}.
     */
    static String immutableTarget(JsonNode operations) {
        if (operations == null || !operations.isArray()) {
            return null;
        }
        for (JsonNode operation : operations) {
            for (String field : new String[]{"path", "from"}) {
                JsonNode pointer = operation.get(field);
                if (pointer == null || !pointer.isString()) {
                    continue;
                }
                String value = pointer.asString();
                if (value.isEmpty() || value.equals("/id") || value.startsWith("/id/")) {
                    return "id";
                }
                if (value.equals("/status") || value.startsWith("/status/")) {
                    return "status";
                }
            }
        }
        return null;
    }

    private PaymentMethod applyPatchToPaymentMethod(JsonPatch patch, PaymentMethod targetPaymentMethod) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetPaymentMethod, PaymentMethod.class);
    }

    public Mono<ServerResponse> updatePaymentMethod(ServerRequest request) {
        String paymentMethodId = request.pathVariable("paymentmethod_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.paymentMethodManagerInputPort.findPaymentMethodById(tenant, paymentMethodId)
                                .flatMap(PaymentMethod ->
                                        request.bodyToMono(JsonNode.class)
                                                .flatMap(body -> {
                                                    // Review of 2026-11-07: the id and the status cannot be patched (400, read AFTER
                                                    // the permission check). The `/id` patch was ignored without a word when the method was re-read.
                                                    String immutable = immutableTarget(body);
                                                    return immutable == null
                                                            ? Mono.just(JsonUtils.toJsonPatch(body))
                                                            : Mono.error(StandardErrorCodes.INVALID_PAYMENT_METHOD.wrapAsException(
                                                            "the " + immutable + " of a payment method can not be changed"));
                                                })
                                                .flatMap(p ->
                                                        this.paymentMethodManagerInputPort.updatePaymentMethod(tenant, PaymentMethod, applyPatchToPaymentMethod(p, PaymentMethod))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_PAYMENT_METHOD)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethodId))
                                ));
    }

    public Mono<ServerResponse> findPaymentMethodById(ServerRequest request) {
        String paymentMethodById = request.pathVariable("paymentmethod_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.paymentMethodManagerInputPort.findPaymentMethodById(tenant, paymentMethodById)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_PAYMENT_METHOD)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethodById))
                                        )));
    }

    public Mono<ServerResponse> create(ServerRequest request) {
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                {
                                    Mono<PaymentMethod> paymentMethodMono = request.bodyToMono(PaymentMethod.class);
                                    return paymentMethodMono
                                            .flatMap(paymentMethod -> this.paymentMethodManagerInputPort.createPaymentMethod(tenant, paymentMethod, evidence(request)))
                                            .flatMap(m -> ServerResponse.created(request.uriBuilder().build())
                                                    .contentType(Constants.DATA_PAYMENT_METHOD)
                                                    .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                    .bodyValue(m));
                                }
                        ));
    }

    public Mono<ServerResponse> deletePaymentMethodById(ServerRequest request) {
        String paymentMethodById = request.pathVariable("paymentmethod_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.paymentMethodManagerInputPort.deletePaymentMethodById(tenant, paymentMethodById)
                                        .flatMap(m -> ServerResponse.accepted().build())
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.PAYMENT_METHOD_NOT_FOUND.getError(paymentMethodById))
                                        )
                        ));
    }


    private static final java.util.regex.Pattern IP_LITERAL = java.util.regex.Pattern.compile("^[0-9A-Fa-f:.]{2,45}$");

    /**
     * The evidence of consent for a SEPA mandate: {@code X-Real-IP} (overwritten by the NGINX ingress), never
     * {@code X-Forwarded-For}, whose leftmost entry comes from the caller (rule 10); and the browser.
     */
    static graal.systems.billing.MandateEvidence evidence(ServerRequest request) {
        String ip = request.headers().firstHeader("X-Real-IP");
        if (ip != null) {
            ip = ip.trim();
            if (!IP_LITERAL.matcher(ip).matches()) {
                ip = null;
            }
        }
        return new graal.systems.billing.MandateEvidence(ip, request.headers().firstHeader(org.springframework.http.HttpHeaders.USER_AGENT));
    }
}

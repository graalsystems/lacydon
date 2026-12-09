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
     * L'administrateur de la PLATEFORME (2026-10-03). Avant : tout jeton dont {@code iss} finit par
     * {@code realms/admin} — une Application ou une identité de job du locataire {@code graal-admin}
     * comprises, sans le rôle {@code platform-admin}. Garde : {@code PlatformAdministratorOnlyTest}.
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
     * {@code id} ou {@code status} si une opération du patch les vise ({@code path} ou {@code from}, la racine
     * {@code ""} comprise : remplacer tout le document les viserait aussi) ; sinon {@code null}.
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
                                                    // Revue du 2026-11-07 : l'identifiant et le statut ne se patchent pas (400, lu APRÈS
                                                    // le droit). Le patch de `/id` était ignoré sans un mot par la relecture du moyen.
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
     * La preuve de consentement d'un mandat SEPA : {@code X-Real-IP} (écrasé par l'ingress NGINX), jamais
     * {@code X-Forwarded-For}, dont l'entrée de gauche vient de l'appelant (règle 10) ; et le navigateur.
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

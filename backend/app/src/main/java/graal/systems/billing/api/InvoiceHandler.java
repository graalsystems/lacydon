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
import graal.systems.billing.Invoice;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.port.InvoiceManagerInputPort;
import graal.systems.core.Views;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.JacksonCodecSupport;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.util.Optional;

import static graal.systems.billing.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class InvoiceHandler {

    private final graal.systems.security.rbac.RbacService rbacService;

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final InvoiceManagerInputPort invoiceManagerInputPort;
    private final ObjectMapper objectMapper;

    /**
     * The PLATFORM administrator (2026-10-03). Before: any token whose {@code iss} ends with
     * {@code realms/admin} — including an Application or a job identity of the {@code graal-admin}
     * tenant, without the {@code platform-admin} role. Guard: {@code PlatformAdministratorOnlyTest}.
     */
    private Mono<Boolean> isAdmin() {
        return this.rbacService.isPlatformAdministrator();
    }

    public Mono<ServerResponse> downloadInvoice(ServerRequest request) {
        String invoiceId = request.pathVariable("invoice_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.invoiceManagerInputPort.downloadInvoiceById(tenant, invoiceId)
                        .flatMap(m -> ServerResponse
                                .ok()
                                .contentType(MediaType.asMediaType(m.getMetadata().getContentType()))
                                .contentLength(m.getMetadata().getSize())
                                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + m.getMetadata().getFilename() + "\"")
                                .body(BodyInserters.fromPublisher(m.toDataBuffer(), DataBuffer.class))
                        )
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoiceId))
                        ));
    }

    public Mono<ServerResponse> findInvoiceByInvoiceId(ServerRequest request) {
        String invoiceId = request.pathVariable("invoice_id");
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.invoiceManagerInputPort.findInvoiceByInvoiceId(tenant, invoiceId)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_INVOICE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoiceId))
                                        )));
    }

    /**
     * {@code POST /invoices?month=YYYY-MM}: issues the invoice of a month (L01, 2026-10-10; 501 before).
     * Without {@code month}, the current month. An unreadable month: 400 {@code WRONG_TYPE_PARAMETER}.
     */
    public Mono<ServerResponse> create(ServerRequest request) {
        // Permission BEFORE reading the parameter (RightBeforeValidationTest): a refusal says nothing of the month.
        return isAdmin()
                .flatMap(isAdmin -> isAdmin ? this.tenantWebArgumentResolver.getTenant(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(tenant -> month(request)
                        .flatMap(month -> this.invoiceManagerInputPort.createInvoice(tenant, month))
                        .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                .contentType(Constants.DATA_INVOICE)
                                .bodyValue(m)));
    }

    static Mono<Optional<java.time.YearMonth>> month(ServerRequest request) {
        Optional<String> value = request.queryParam("month").filter(m -> !m.isBlank());
        try {
            return Mono.just(value.map(java.time.YearMonth::parse));
        } catch (java.time.format.DateTimeParseException e) {
            return Mono.error(graal.systems.core.SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("month", "YYYY-MM", value.orElse("")));
        }
    }

    public Mono<ServerResponse> findInvoices(ServerRequest request) {
        Optional<String> status = request.queryParam("status");
        Pageable pageRequest = PageUtils.getPageable(request);
        return isAdmin()
                .flatMap(isAdmin -> this.tenantWebArgumentResolver.getTenant(request)
                        .flatMap(tenant ->
                                this.invoiceManagerInputPort.findInvoices(tenant, pageRequest, status)
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_INVOICE)
                                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, isAdmin ? Views.Internal.class : Views.Public.class)
                                                .bodyValue(m))
                        ));
    }

//    public Mono<ServerResponse> deleteInvoiceByInvoiceId(ServerRequest request) {
//        String invoiceId = request.pathVariable("invoice_id");
//        return this.tenantWebArgumentResolver.getTenant(request)
//                .flatMap(tenant ->
//                        this.invoiceManagerInputPort.deleteInvoiceByInvoiceId(tenant, invoiceId)
//                                .flatMap(m -> ServerResponse.accepted().build())
//                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
//                                        .contentType(SharedRestConstants.DATA_ERROR)
//                                        .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoiceId))
//                                )
//                );
//    }

    /** {@code DELETE /invoices/{id}}: permission first (platform only), then existence, then the "paid" rule. */
    public Mono<ServerResponse> deleteInvoiceById(ServerRequest request) {
        String invoiceId = request.pathVariable("invoice_id");
        return this.rbacService.isPlatformAdministrator()
                .flatMap(isAdmin -> isAdmin ? this.tenantWebArgumentResolver.getTenant(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(tenant ->
                        this.invoiceManagerInputPort.deleteInvoiceByInvoiceId(tenant, invoiceId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoiceId))
                                )
                );
    }

    private Invoice applyPatchToInvoice(JsonPatch patch, Invoice targetInvoice) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetInvoice, Invoice.class);
    }

    public Mono<ServerResponse> updateInvoice(ServerRequest request) {
        String projectId = request.pathVariable("invoice_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.invoiceManagerInputPort.findInvoiceByInvoiceId(tenant, projectId)
                                .flatMap(invoice ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.invoiceManagerInputPort.updateInvoice(tenant, invoice, applyPatchToInvoice(p, invoice))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_INVOICE)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(projectId))
                                )
                );
    }

    /**
     * {@code POST /invoices/{id}/credit-notes} ({@code cancelInvoice}, ADR 0038): 201 with the CREDIT NOTE.
     * Permission
     * before anything else (platform administrator), then 404 if the invoice does not exist.
     */
    public Mono<ServerResponse> cancelInvoice(ServerRequest request) {
        String invoiceId = request.pathVariable("invoice_id");
        return isAdmin()
                .flatMap(isAdmin -> isAdmin ? this.tenantWebArgumentResolver.getTenant(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(tenant -> this.invoiceManagerInputPort.cancelInvoice(tenant, invoiceId)
                        .flatMap(credit -> ServerResponse.created(java.net.URI.create(Constants.V1 + "/invoices/" + credit.getId()))
                                .contentType(Constants.DATA_INVOICE)
                                .hint(JacksonCodecSupport.JSON_VIEW_HINT, Views.Internal.class)
                                .bodyValue(credit))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(DATA_ERROR)
                                .bodyValue(StandardErrorCodes.INVOICE_NOT_FOUND.getError(invoiceId))));
    }
}

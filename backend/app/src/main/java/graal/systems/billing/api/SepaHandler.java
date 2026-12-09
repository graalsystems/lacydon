package graal.systems.billing.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.port.SepaDirectDebitManagerInputPort;
import graal.systems.core.SharedErrorCodes;
import graal.systems.security.rbac.RbacService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * {@code POST /sepa/direct-debits?collection_date=YYYY-MM-DD} ({@code createSepaDirectDebits}, ADR 0038) :
 * le fichier {@code pain.008.001.08} des prélèvements dus, en pièce jointe ; 204 s'il n'y a rien à
 * présenter. Administrateur de la plateforme seul, vérifié AVANT de lire le paramètre.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SepaHandler {

    static final MediaType XML = MediaType.parseMediaType("application/xml;charset=UTF-8");

    private final RbacService rbacService;
    private final SepaDirectDebitManagerInputPort sepaDirectDebitManagerInputPort;

    public Mono<ServerResponse> createDirectDebits(ServerRequest request) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(isAdmin -> isAdmin ? collectionDate(request)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()))
                .flatMap(date -> this.sepaDirectDebitManagerInputPort.createBatch(date)
                        .flatMap(batch -> ServerResponse.ok()
                                .contentType(XML)
                                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + batch.messageId() + ".xml\"")
                                .header("X-Sepa-Transactions", Integer.toString(batch.transactions()))
                                .header("X-Sepa-Control-Sum", batch.total().toPlainString())
                                .bodyValue(batch.xml()))
                        .switchIfEmpty(ServerResponse.noContent().build()));
    }

    static Mono<Optional<LocalDate>> collectionDate(ServerRequest request) {
        Optional<String> value = request.queryParam("collection_date").filter(v -> !v.isBlank());
        try {
            return Mono.just(value.map(LocalDate::parse));
        } catch (DateTimeParseException e) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("collection_date", "YYYY-MM-DD", value.orElse("")));
        }
    }
}

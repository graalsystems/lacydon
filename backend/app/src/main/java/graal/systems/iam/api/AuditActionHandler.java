package graal.systems.iam.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.SharedErrorCodes;
import graal.systems.iam.AuditAction;
import graal.systems.iam.AuditActionCursor;
import graal.systems.iam.AuditActionQuery;
import graal.systems.iam.port.AuditActionManagerInputPort;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * {@code GET /audit/actions} ({@code findAuditActions}) : une page du journal d'audit des actions,
 * de la plus recente a la plus ancienne. Le curseur de la page suivante part dans l'en-tete
 * {@code X-Cursor}, comme pour les logs d'un run ; il est absent sur la derniere page.
 */
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class AuditActionHandler {

    public static final String X_CURSOR = "X-Cursor";

    private static final Set<String> PRINCIPAL_TYPES = Set.of("USER", "CLIENT", "DEVICE", AuditAction.SCIM);
    private static final Set<String> RESULTS = Set.of(AuditAction.ALLOWED, AuditAction.DENIED);
    private static final Set<String> ACTORS = Set.of(AuditAction.HUMAN, AuditAction.AGENT, AuditAction.DEVICE, AuditAction.SCIM);
    private static final Set<String> KINDS = Set.of(AuditAction.READ, AuditAction.WRITE);
    private static final Set<String> FORMATS = Set.of("CSV", "JSON");
    public static final MediaType TEXT_CSV = MediaType.parseMediaType("text/csv;charset=UTF-8");

    private final AuditActionManagerInputPort auditActionManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;

    public Mono<ServerResponse> findAuditActions(ServerRequest request) {
        AuditActionQuery query;
        try {
            query = query(request);
        } catch (InternalException e) {
            return Mono.error(e);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.auditActionManagerInputPort.findAuditActions(tenant, query))
                .flatMap(page -> {
                    ServerResponse.BodyBuilder ok = ServerResponse.ok().contentType(Constants.DATA_AUDIT_ACTION);
                    if (page.next() != null) {
                        ok = ok.header(X_CURSOR, page.next().encode());
                    }
                    return ok.bodyValue(page.actions());
                });
    }

    /**
     * F8.10 : {@code GET /audit/actions/export} — tout le journal filtre, en CSV ou en JSON (tableau),
     * en piece jointe. Memes filtres que la liste, sans curseur ni limite (plafond
     * {@link AuditActionQuery#EXPORT_MAX_ROWS}). {@code format=csv|json} ; a defaut, {@code Accept:
     * text/csv} choisit le CSV, tout le reste le JSON. Le refus RBAC part AVANT la premiere ligne.
     */
    public Mono<ServerResponse> exportAuditActions(ServerRequest request) {
        AuditActionQuery query;
        boolean csv;
        try {
            query = query(request);
            String format = oneOf(request, "format", FORMATS);
            csv = format != null ? "CSV".equals(format)
                    : request.headers().accept().stream().anyMatch(type -> "text".equals(type.getType()) && "csv".equals(type.getSubtype()));
        } catch (InternalException e) {
            return Mono.error(e);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.auditActionManagerInputPort.exportAuditActions(tenant, query)
                        .flatMap(rows -> {
                            String file = "audit-" + AuditCsv.safeFileName(tenant.getId()) + "-"
                                    + java.time.LocalDate.now(java.time.ZoneOffset.UTC) + (csv ? ".csv" : ".json");
                            ServerResponse.BodyBuilder ok = ServerResponse.ok()
                                    .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + file + "\"")
                                    .header(org.springframework.http.HttpHeaders.CACHE_CONTROL, "no-store");
                            if (csv) {
                                return ok.contentType(TEXT_CSV).body(org.springframework.web.reactive.function.BodyInserters
                                        .fromDataBuffers(AuditCsv.encode(rows)));
                            }
                            return ok.contentType(MediaType.APPLICATION_JSON).body(rows, AuditAction.class);
                        }));
    }

    static AuditActionQuery query(ServerRequest request) {
        String cursor = text(request, "cursor");
        AuditActionCursor after = null;
        if (cursor != null) {
            try {
                after = AuditActionCursor.decode(cursor);
            } catch (IllegalArgumentException e) {
                throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("cursor", "a cursor returned by X-Cursor", cursor);
            }
        }
        return AuditActionQuery.builder()
                .from(instant(request, "from"))
                .to(instant(request, "to"))
                .principalType(oneOf(request, "principal_type", PRINCIPAL_TYPES))
                .principalId(text(request, "principal_id"))
                .projectId(text(request, "project_id"))
                .action(text(request, "action"))
                .result(oneOf(request, "result", RESULTS))
                .actor(oneOf(request, "actor", ACTORS))
                .kind(oneOf(request, "kind", KINDS))
                .externalRef(externalRef(request))
                .after(after)
                .limit(limit(request))
                .build();
    }

    private static String text(ServerRequest request, String name) {
        Optional<String> value = request.queryParam(name).map(String::trim).filter(v -> !v.isEmpty());
        return value.orElse(null);
    }

    /** Le filtre {@code external_ref} : les mêmes bornes que celle posée au lancement d'un run (256 caractères, sans caractère de contrôle). */
    private static String externalRef(ServerRequest request) {
        String value = text(request, "external_ref");
        if (value != null && (value.codePointCount(0, value.length()) > 256 || value.codePoints().anyMatch(Character::isISOControl))) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("external_ref", "a string of at most 256 characters, without control characters", value);
        }
        return value;
    }

    private static Instant instant(ServerRequest request, String name) {
        String value = text(request, name);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "an ISO-8601 instant", value);
        }
    }

    private static String oneOf(ServerRequest request, String name, Set<String> allowed) {
        String value = text(request, name);
        if (value == null) {
            return null;
        }
        String upper = value.toUpperCase(Locale.ROOT);
        if (!allowed.contains(upper)) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException(name, "one of " + String.join(", ", allowed.stream().sorted().toList()), value);
        }
        return upper;
    }

    private static int limit(ServerRequest request) {
        String value = text(request, "limit");
        if (value == null) {
            return AuditActionQuery.DEFAULT_LIMIT;
        }
        try {
            int limit = Integer.parseInt(value);
            if (limit < 1 || limit > AuditActionQuery.MAX_LIMIT) {
                throw new NumberFormatException();
            }
            return limit;
        } catch (NumberFormatException e) {
            throw SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("limit", "an integer from 1 to " + AuditActionQuery.MAX_LIMIT, value);
        }
    }
}

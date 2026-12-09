package graal.systems.iam.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.iam.AuditAction;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Function;

/**
 * L'export CSV du journal d'audit (F8.10, 2026-10-10) : RFC 4180 (virgule, guillemets doubles,
 * CRLF), une ligne d'en-tete, une ligne par action, en UTF-8 — ecrit ligne a ligne, jamais toute
 * la page en memoire.
 *
 * <p><strong>Injection de formule</strong> : une cellule qui commence par {@code =}, {@code +},
 * {@code -}, {@code @}, tabulation ou retour chariot est prefixee d'une apostrophe. Un chemin, un
 * nom d'utilisateur ou un {@code azp} viennent de l'appelant ; un tableur ouvrirait sinon
 * {@code =HYPERLINK(...)} comme une formule (OWASP, « CSV Injection »).</p>
 */
public final class AuditCsv {

    /** L'ordre des colonnes : c'est le contrat de l'export, il ne change que par ajout en fin. */
    static final List<Column> COLUMNS = List.of(
            new Column("created", a -> a.created() == null ? null : a.created().toString()),
            new Column("actor", AuditAction::actor),
            new Column("kind", AuditAction::kind),
            new Column("principal_type", AuditAction::principalType),
            new Column("principal_id", AuditAction::principalId),
            new Column("principal_name", AuditAction::principalName),
            new Column("azp", AuditAction::azp),
            new Column("project_id", AuditAction::projectId),
            new Column("resource_type", AuditAction::resourceType),
            new Column("resource_id", AuditAction::resourceId),
            new Column("action", AuditAction::action),
            new Column("operation_id", AuditAction::operationId),
            new Column("method", AuditAction::method),
            new Column("path", AuditAction::path),
            new Column("result", AuditAction::result),
            new Column("http_status", a -> a.httpStatus() == null ? null : a.httpStatus().toString()),
            new Column("request_id", AuditAction::requestId),
            new Column("ip", AuditAction::ip),
            new Column("id", AuditAction::id),
            // 2026-12-05 : ajout en fin, comme le veut le contrat de l'export.
            new Column("external_ref", AuditAction::externalRef));

    record Column(String name, Function<AuditAction, String> value) {
    }

    private AuditCsv() {
    }

    static Flux<DataBuffer> encode(Flux<AuditAction> rows) {
        return Flux.concat(Flux.just(header()), rows.map(AuditCsv::line))
                .map(line -> DefaultDataBufferFactory.sharedInstance.wrap(line.getBytes(StandardCharsets.UTF_8)));
    }

    static String header() {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < COLUMNS.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(COLUMNS.get(i).name());
        }
        return out.append("\r\n").toString();
    }

    static String line(AuditAction action) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < COLUMNS.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(cell(COLUMNS.get(i).value().apply(action)));
        }
        return out.append("\r\n").toString();
    }

    static String cell(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String safe = value;
        char first = value.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            safe = "'" + value;
        }
        boolean quote = safe.indexOf(',') >= 0 || safe.indexOf('"') >= 0 || safe.indexOf('\n') >= 0
                || safe.indexOf('\r') >= 0 || !safe.equals(value);
        return quote ? '"' + safe.replace("\"", "\"\"") + '"' : safe;
    }

    /** Un identifiant de locataire dans un nom de fichier : lettres, chiffres, tiret, souligne. */
    static String safeFileName(String value) {
        return value == null ? "locataire" : value.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}

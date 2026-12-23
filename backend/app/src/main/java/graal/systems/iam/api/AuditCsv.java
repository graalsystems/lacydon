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
 * The CSV export of the audit log (F8.10, 2026-10-10): RFC 4180 (comma, double quotes,
 * CRLF), a header line, one line per action, in UTF-8 — written line by line, never the whole
 * page in memory.
 *
 * <p><strong>Formula injection</strong>: a cell that starts with {@code =}, {@code +},
 * {@code -}, {@code @}, tab or carriage return is prefixed with an apostrophe. A path, a
 * user name or an {@code azp} come from the caller; a spreadsheet would otherwise open
 * {@code =HYPERLINK(...)} as a formula (OWASP, "CSV Injection").</p>
 */
public final class AuditCsv {

    /** The column order: it is the contract of the export, it only changes by appending at the end. */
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
            // 2026-12-05: appended at the end, as the export contract wants.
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

    /** A tenant id in a file name: letters, digits, hyphen, underscore. */
    static String safeFileName(String value) {
        return value == null ? "tenant" : value.replaceAll("[^A-Za-z0-9_-]", "_");
    }
}

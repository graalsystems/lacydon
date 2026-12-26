package graal.systems.system.api.sqlendpoint;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.system.LakeSession;
import graal.systems.system.TenantSchemas;
import graal.systems.system.port.LakeAccessInputPort;
import org.springframework.http.HttpHeaders;
import reactor.core.publisher.Mono;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Whether a person may read every table their statement names (ADR 0139), asked before the engine sees it. The engine
 * resolves names, columns and types before it asks for rights: its errors would tell somebody who may not read a table
 * that it is there, and what its columns are.
 *
 * <p>The question is the one the engine asks afterwards, so nothing is refused here that it would have let through.</p>
 */
final class NamedTables {

    private static final String LAKE = "iceberg";
    private static final String INFORMATION_SCHEMA = "information_schema";
    /** Lists the engine makes itself, and filters line by line. */
    private static final String SYSTEM = "system";

    private final LakeAccessInputPort lake;

    NamedTables(LakeAccessInputPort lake) {
        this.lake = lake;
    }

    /**
     * @param names    as {@link graal.systems.system.ReadTables} gives them: one to three parts, in lowercase
     * @param toEngine what the engine will receive: it completes a short name from the same headers
     */
    Mono<Boolean> readable(Tenant tenant, LakeSession session, List<List<String>> names, HttpHeaders toEngine) {
        Set<TableEngine> asked = new HashSet<>();
        for (List<String> name : names) {
            String schema = name.size() > 1 ? name.get(name.size() - 2) : header(toEngine, TrinoHeaders.SCHEMA);
            String catalog = name.size() > 2 ? name.get(name.size() - 3) : header(toEngine, TrinoHeaders.CATALOG);
            // Nothing completes the name: the engine looks for no table, and says so.
            if (schema == null || catalog == null || isList(catalog, schema)) {
                continue;
            }
            Optional<TableEngine> table = name.size() > 3 ? Optional.empty()
                    : ofTheLake(tenant, catalog, schema, name.getLast());
            if (table.isEmpty()) {
                return Mono.just(false);
            }
            asked.add(table.get());
        }
        return asked.isEmpty() ? Mono.just(true)
                : this.lake.readableAmong(tenant, session, asked).collect(Collectors.toSet()).map(readable -> readable.containsAll(asked));
    }

    private static String header(HttpHeaders headers, String name) {
        String value = headers.getFirst(name);
        return value == null ? null : value.toLowerCase(Locale.ENGLISH);
    }

    private static boolean isList(String catalog, String schema) {
        return SYSTEM.equals(catalog) || (LAKE.equals(catalog) && INFORMATION_SCHEMA.equals(schema));
    }

    /** {@code t$files}, {@code t$snapshots}…: they follow their table. */
    private static Optional<TableEngine> ofTheLake(Tenant tenant, String catalog, String schema, String name) {
        int metadata = name.indexOf('$');
        String table = metadata < 0 ? name : name.substring(0, metadata);
        return LAKE.equals(catalog) && TenantSchemas.of(tenant).equals(schema)
                ? Optional.of(new TableEngine(catalog, schema, table)) : Optional.empty();
    }
}

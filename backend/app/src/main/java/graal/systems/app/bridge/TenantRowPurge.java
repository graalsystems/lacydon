package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The ROWS of a deleted tenant, after {@link TenantResourcePurge} removed what lives outside the database.
 *
 * <p>The tables are read from the database's own catalog at the moment of the deletion: every table of the platform's
 * schemas that has a {@code tenant_id} column, except the {@link #KEPT} ones, so that a table added later is covered
 * without anybody thinking of it. Schemas that are not the platform's are never touched.</p>
 *
 * <p>No transaction: each statement removes at most {@link #BATCH} rows and commits, so that none runs for long on a
 * table of run log lines. A table that refuses is logged and the others go on; referencing tables go first, and what
 * failed is tried again.</p>
 */
@Slf4j
@Service
public class TenantRowPurge {

    static final List<String> SCHEMAS = List.of("s_ai", "s_billing", "s_firewall", "s_iam", "s_meta", "s_notification",
            "s_support", "s_system", "s_tenant");

    /** The closed list of what a deletion keeps, with the reason. */
    static final Map<String, String> KEPT = Map.ofEntries(
            Map.entry("s_iam.audit_action", "the action log is append-only: the database refuses to delete from it"),
            Map.entry("s_billing.usage", "accounting: what was consumed"),
            Map.entry("s_billing.invoice", "accounting: the invoices and credit notes issued"),
            Map.entry("s_billing.invoice_item", "accounting: the lines of those invoices"),
            Map.entry("s_billing.subscription", "accounting: whom the invoices were issued to"),
            Map.entry("s_billing.transaction", "accounting: the payments"),
            Map.entry("s_billing.payment_method", "accounting: what the payments were made with"),
            Map.entry("s_billing.sepa_mandate", "accounting: the authority under which direct debits were collected"),
            Map.entry("s_ai.llm_usage", "accounting: what was consumed through the model gateway"),
            Map.entry("s_system.iceberg_table_purge", "pending work: the files of dropped tables and deleted tenants that remain to be erased"));

    // Not here: the anti-replay nonces of a device, which hold its id and a random value and expire on their own.

    /** Tables that belong to a tenant through a parent or their key, emptied while the parent is still there. */
    private static final List<Owned> OWNED = List.of(
            new Owned("s_system", "dependency", "runtime_version_id in (select v.id from s_system.runtime_version v"
                    + " join s_system.runtime r on r.id = v.runtime_id where r.tenant_id = :tenant)"),
            new Owned("s_system", "runtime_version", "runtime_id in (select id from s_system.runtime where tenant_id = :tenant)"),
            new Owned("s_iam", "permission", "role_id in (select id from s_iam.role where tenant_id = :tenant)"),
            // The white label is keyed by the tenant's own id.
            new Owned("s_system", "style_logo", "id = :tenant"),
            new Owned("s_system", "style", "id = :tenant"));

    static final int BATCH = 5000;

    private static final int PASSES = 3;

    private final DatabaseClient databaseClient;
    private final int batch;

    @Autowired
    public TenantRowPurge(DatabaseClient databaseClient) {
        this(databaseClient, BATCH);
    }

    TenantRowPurge(DatabaseClient databaseClient, int batch) {
        this.databaseClient = databaseClient;
        this.batch = batch;
    }

    private record Owned(String schema, String table, String condition) {
        String name() {
            return this.schema + "." + this.table;
        }
    }

    public Mono<Void> purge(Tenant tenant) {
        return Flux.fromIterable(OWNED)
                .concatMap(owned -> delete(tenant, owned).onErrorResume(error -> {
                    log.error("Tenant {}: rows of {} not erased, they remain", tenant.getId(), owned.name(), error);
                    return Mono.just(0L);
                }))
                .then(Mono.defer(this::tables))
                .flatMap(tables -> pass(tenant, tables, PASSES));
    }

    private Mono<Void> pass(Tenant tenant, List<Owned> tables, int remaining) {
        List<Owned> failed = new ArrayList<>();
        return Flux.fromIterable(tables)
                .concatMap(table -> delete(tenant, table).onErrorResume(error -> {
                    failed.add(table);
                    if (remaining == 1) {
                        log.error("Tenant {}: rows of {} not erased, they remain", tenant.getId(), table.name(), error);
                    }
                    return Mono.just(0L);
                }))
                .reduce(0L, Long::sum)
                .doOnNext(n -> log.info("Tenant {}: {} row(s) erased", tenant.getId(), n))
                .then(Mono.defer(() -> failed.isEmpty() || remaining == 1
                        ? Mono.<Void>empty() : pass(tenant, failed, remaining - 1)));
    }

    /** Batch after batch, until one comes back incomplete. */
    private Mono<Long> delete(Tenant tenant, Owned owned) {
        String table = quoted(owned.schema()) + "." + quoted(owned.table());
        String sql = "delete from " + table + " where ctid = any(array(select ctid from " + table
                + " where " + owned.condition() + " limit " + this.batch + ")) and " + owned.condition();
        Mono<Long> once = Mono.defer(() -> this.databaseClient.sql(sql)
                .bind("tenant", tenant.getId())
                .fetch()
                .rowsUpdated());
        return once.expand(n -> n < this.batch ? Mono.empty() : once)
                .reduce(0L, Long::sum);
    }

    /** The platform's tables with a {@code tenant_id}, the referencing ones before the referenced ones. */
    private Mono<List<Owned>> tables() {
        Mono<List<String[]>> names = this.databaseClient.sql("""
                        select n.nspname, c.relname
                          from pg_attribute a
                          join pg_class c on c.oid = a.attrelid
                          join pg_namespace n on n.oid = c.relnamespace
                         where a.attname = 'tenant_id' and not a.attisdropped
                           and c.relkind in ('r', 'p') and not c.relispartition
                           and n.nspname = any(:schemas)
                         order by 1, 2
                        """)
                .bind("schemas", SCHEMAS.toArray(String[]::new))
                .map((row, meta) -> new String[]{row.get(0, String.class), row.get(1, String.class)})
                .all()
                .collectList();
        Mono<List<String[]>> references = this.databaseClient.sql("""
                        select fn.nspname || '.' || f.relname, tn.nspname || '.' || t.relname
                          from pg_constraint k
                          join pg_class f on f.oid = k.conrelid
                          join pg_namespace fn on fn.oid = f.relnamespace
                          join pg_class t on t.oid = k.confrelid
                          join pg_namespace tn on tn.oid = t.relnamespace
                         where k.contype = 'f'
                        """)
                .map((row, meta) -> new String[]{row.get(0, String.class), row.get(1, String.class)})
                .all()
                .collectList();
        return names.flatMap(found -> references.map(edges -> ordered(found.stream()
                .map(name -> new Owned(name[0], name[1], "tenant_id = :tenant"))
                .filter(owned -> !KEPT.containsKey(owned.name()))
                .toList(), edges)));
    }

    /** A referenced table waits for those that reference it, so that no cascade removes their rows at once. */
    private static List<Owned> ordered(Collection<Owned> tables, List<String[]> edges) {
        List<Owned> left = new ArrayList<>(tables);
        List<Owned> ordered = new ArrayList<>();
        while (!left.isEmpty()) {
            Set<String> names = new HashSet<>();
            left.forEach(t -> names.add(t.name()));
            Set<String> referenced = new HashSet<>();
            edges.stream()
                    .filter(e -> !e[0].equals(e[1]) && names.contains(e[0]))
                    .forEach(e -> referenced.add(e[1]));
            List<Owned> free = left.stream().filter(t -> !referenced.contains(t.name())).toList();
            // A cycle: take what is left as it is.
            List<Owned> next = free.isEmpty() ? List.copyOf(left) : free;
            ordered.addAll(next);
            left.removeAll(next);
        }
        return ordered;
    }

    private static String quoted(String identifier) {
        return '"' + identifier.replace("\"", "\"\"") + '"';
    }
}

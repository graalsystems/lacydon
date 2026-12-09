package graal.systems.meta.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.json.JsonUtils;
import graal.systems.meta.CatalogSynchronization;
import graal.systems.meta.adapter.CatalogSyncRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * {@code s_meta.catalog_sync} : l'état de la synchronisation ET le bail entre répliques. Le bail se prend
 * par UNE écriture atomique ; deux répliques qui la tentent en même temps : PostgreSQL en sérialise une,
 * l'autre trouve {@code lease_until} dans le futur et ne prend rien. Un bail perdu (réplique morte) expire
 * à {@code lease_until}. Horloge : celle de la base ({@code now()}), commune aux répliques.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2DbcCatalogSyncRepositoryAdapterImpl implements CatalogSyncRepositoryAdapter {

    private final DatabaseClient databaseClient;
    private final ObjectMapper objectMapper;

    @Override
    public Mono<Boolean> tryLease(Tenant tenant, String layer, String owner, String trigger, Duration ttl) {
        return this.databaseClient.sql("""
                        insert into s_meta.catalog_sync(tenant_id, layer, status, trigger, lease_owner, lease_until, started, requested_at)
                        values (:tenant_id, :layer, 'running', :trigger, :owner, now() + make_interval(secs => :ttl), now(), null)
                        on conflict (tenant_id, layer) do update
                        set status = 'running', trigger = excluded.trigger, lease_owner = excluded.lease_owner,
                            lease_until = excluded.lease_until, started = excluded.started, requested_at = null
                        where s_meta.catalog_sync.lease_until is null or s_meta.catalog_sync.lease_until < now()""")
                .bind("tenant_id", tenant.getId()).bind("layer", layer).bind("trigger", trigger).bind("owner", owner)
                .bind("ttl", (double) ttl.toSeconds())
                .fetch().rowsUpdated()
                .map(rows -> rows > 0);
    }

    @Override
    public Mono<Void> request(Tenant tenant, String layer) {
        return this.databaseClient.sql("update s_meta.catalog_sync set requested_at = now() where tenant_id = :tenant_id and layer = :layer")
                .bind("tenant_id", tenant.getId()).bind("layer", layer)
                .fetch().rowsUpdated().then();
    }

    @Override
    public Mono<Boolean> release(Tenant tenant, String layer, String owner, CatalogSynchronization report) {
        return this.databaseClient.sql("""
                        update s_meta.catalog_sync set status = :status, lease_owner = null, lease_until = null, finished = now(),
                               report = :report, error = :error
                        where tenant_id = :tenant_id and layer = :layer and lease_owner = :owner
                        returning (requested_at is not null and requested_at >= started) as again""")
                .bind("status", report.status())
                .bind("report", JsonUtils.toJson(this.objectMapper, report, new tools.jackson.core.type.TypeReference<CatalogSynchronization>() {
                }))
                .bind("error", fromOrEmpty(report.error(), String.class))
                .bind("tenant_id", tenant.getId()).bind("layer", layer).bind("owner", owner)
                .map((row, meta) -> Boolean.TRUE.equals(row.get("again", Boolean.class)))
                .one()
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<CatalogSynchronization> last(Tenant tenant, String layer) {
        return this.databaseClient.sql("""
                        select status, trigger, started, finished, report, error, lease_until > now() as leased
                        from s_meta.catalog_sync where tenant_id = :tenant_id and layer = :layer""")
                .bind("tenant_id", tenant.getId()).bind("layer", layer)
                .map((row, meta) -> {
                    String report = row.get("report", String.class);
                    boolean leased = Boolean.TRUE.equals(row.get("leased", Boolean.class));
                    CatalogSynchronization last = report == null ? null
                            : JsonUtils.parseJson(this.objectMapper, report, new tools.jackson.core.type.TypeReference<CatalogSynchronization>() {
                    });
                    if (leased || last == null) {
                        // un tour en cours (ou jamais fini) : l'état de la ligne, pas le compte rendu précédent
                        return new CatalogSynchronization(layer, leased ? CatalogSynchronization.RUNNING : row.get("status", String.class),
                                row.get("trigger", String.class), instant(row.get("started", OffsetDateTime.class)),
                                leased ? null : instant(row.get("finished", OffsetDateTime.class)), 0, 0, 0, 0, 0, 0, false, row.get("error", String.class));
                    }
                    return last;
                })
                .one();
    }

    private static Instant instant(OffsetDateTime value) {
        return value == null ? null : value.withOffsetSameInstant(ZoneOffset.UTC).toInstant();
    }
}

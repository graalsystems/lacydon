package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.adapter.UsagePeriodRepositoryAdapter;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

/** {@code s_system.usage_period} (changelog {@code job-updates-2026-10-26-usage-period}). */
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class R2dbcUsagePeriodRepositoryAdapterImpl implements UsagePeriodRepositoryAdapter {

    private final DatabaseClient databaseClient;

    @Override
    public Mono<Optional<Instant>> claim(String tenantId, String kind, String resourceId, Instant until) {
        OffsetDateTime at = until.atOffset(ZoneOffset.UTC);
        // UNE instruction : à la première réservation la ligne est insérée (claimed_from nul) ; ensuite, elle
        // n'avance que si la période réservée va plus loin. Le RETURNING ne rend une ligne qu'au gagnant.
        return this.databaseClient.sql("""
                        insert into s_system.usage_period as p (kind, resource_id, tenant_id, billed_until, claimed_from, updated)
                        values (:kind, :resource_id, :tenant_id, :until, null, now())
                        on conflict (kind, resource_id) do update
                           set claimed_from = p.billed_until, billed_until = excluded.billed_until, updated = now()
                         where p.billed_until < excluded.billed_until
                        returning claimed_from
                        """)
                .bind("kind", kind)
                .bind("resource_id", resourceId)
                .bind("tenant_id", tenantId)
                .bind("until", at)
                .map((row, meta) -> Optional.ofNullable(row.get("claimed_from", OffsetDateTime.class)).map(OffsetDateTime::toInstant))
                .one();
    }

    @Override
    public Flux<OpenResource> findOpenResources(Instant boundary) {
        // Les sortes (kind) sont celles de UsagePeriods (domaine). Les dates de création de ces tables sont des
        // `timestamp` (UTC) : comparées après conversion explicite.
        return this.databaseClient.sql("""
                        select r.kind, r.tenant_id, r.id, r.project_id from (
                            select 'endpoint' as kind, tenant_id, id, project_id, cast(created as timestamptz) as since
                              from s_system.endpoint
                            union all
                            select 'workspace', tenant_id, id, project_id, cast(coalesce(started, cast(created as timestamptz)) as timestamptz)
                              from s_system.workspace where stopped = false
                            union all
                            select 'stream', tenant_id, id, null, cast(created as timestamptz)
                              from s_system.stream where type = 'managed'
                            union all
                            select 'datawarehouse', tenant_id, id, null, cast(created as timestamptz)
                              from s_system.datawarehouse where type = 'managed'
                        ) r
                        left join s_system.usage_period p on p.kind = r.kind and p.resource_id = r.id
                        where r.since < :boundary and (p.billed_until is null or p.billed_until < :boundary)
                        order by r.tenant_id, r.kind, r.id
                        """)
                .bind("boundary", boundary.atOffset(ZoneOffset.UTC))
                .map((row, meta) -> new OpenResource(row.get("kind", String.class), row.get("tenant_id", String.class),
                        row.get("id", String.class), row.get("project_id", String.class)))
                .all();
    }
}

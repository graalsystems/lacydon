package graal.systems.system.storage.job.jdbc;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Endpoint;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Metric;
import graal.systems.system.MetricScope;
import graal.systems.system.Project;
import graal.systems.system.ResourceMetrics;
import graal.systems.system.ResourceUsageSample;
import graal.systems.system.Workspace;
import graal.systems.system.adapter.MetricRepositoryAdapter;
import graal.systems.system.adapter.ResourceUsageRepositoryAdapter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.springframework.r2dbc.core.Parameter.fromOrEmpty;

/**
 * Les séries d'usage CPU et mémoire, lues dans {@code s_system.resource_usage} (ADR 0053), que
 * remplit {@code ResourceUsageSampler} à partir de l'API {@code metrics.k8s.io}.
 *
 * <p>Une série se calcule en deux temps : la somme des pods du périmètre à chaque relevé (un run Spark
 * ou un endpoint à trois répliques compte tous ses pods), puis la moyenne de ces sommes par pas
 * ({@code date_bin}), le pas étant celui de l'échantillonneur, allongé pour ne pas dépasser
 * {@link ResourceMetrics#MAX_POINTS} points. CPU en cœurs, mémoire en Mio.</p>
 *
 * <p>Toujours dans le locataire : chaque requête lie {@code tenant_id}. Le droit de lire le périmètre
 * est vérifié par le domaine, avant.</p>
 *
 * <h2>Lecture mixte : relevés fins et cumul horaire (2026-10-19)</h2>
 *
 * <p>Les relevés fins ne vivent que {@code graal.usage.retention.fine} (7 jours) ; au-delà, chaque
 * heure est lue dans {@code s_system.resource_usage_hourly} ({@code ResourceUsageRetention}). La
 * coupure est {@code least(heure(maintenant - fine), fin de la dernière heure cumulée)} : avant elle,
 * le cumul ; après, les relevés fins — une heure n'est jamais comptée deux fois, et un cumul en retard
 * ne fait pas de trou (on lit alors les relevés fins, que la purge n'a pas pu retirer : elle attend le
 * cumul). Les deux parts se fondent par pas en moyenne PONDÉRÉE par le nombre de relevés
 * ({@code sum / samples}), ce qui rend exactement la moyenne des relevés que donnait la seule table
 * fine. Un point venu du cumul porte {@code resolution = "hour"} ; un pas plus court que l'heure n'y
 * subdivise rien (un point par heure).</p>
 */
@Service
public class R2dbcMetricRepositoryAdapterImpl implements MetricRepositoryAdapter, ResourceUsageRepositoryAdapter {

    private static final double MIB = 1024d * 1024d;

    private static final Duration HOUR = Duration.ofHours(1);

    private final DatabaseClient databaseClient;
    private final Duration samplingInterval;
    private final Duration fineRetention;
    private final InstantFactory instantFactory;

    @Autowired
    public R2dbcMetricRepositoryAdapterImpl(DatabaseClient databaseClient,
                                            @Value("${graal.metrics.sampling.interval:PT30S}") Duration samplingInterval,
                                            @Value("${graal.usage.retention.fine:P7D}") Duration fineRetention,
                                            InstantFactory instantFactory) {
        this.databaseClient = databaseClient;
        this.samplingInterval = samplingInterval;
        this.fineRetention = fineRetention;
        this.instantFactory = instantFactory;
    }

    static Instant floorHour(Instant instant) {
        return instant.truncatedTo(ChronoUnit.HOURS);
    }

    /** Le niveau du cumul horaire qui porte un périmètre : le nom de son genre, en minuscules. */
    static String scopeKind(MetricScope scope) {
        return scope.kind().name().toLowerCase(Locale.ROOT);
    }

    /** L'identifiant du périmètre dans le cumul : vide pour le locataire entier. */
    static String scopeKey(MetricScope scope) {
        return scope.kind() == MetricScope.Kind.TENANT ? "" : scope.id();
    }

    /** La condition SQL d'un périmètre : liée en paramètre, jamais concaténée avec une valeur. */
    static String filter(MetricScope scope) {
        return switch (scope.kind()) {
            case RUN -> "scope_type = 'run' and scope_id = :scope_id";
            case JOB -> "scope_type = 'run' and job_id = :scope_id";
            case PROJECT -> "project_id = :scope_id";
            case TENANT -> "true";
            case WORKSPACE -> "scope_type = 'workspace' and scope_id = :scope_id";
            case ENDPOINT -> "scope_type = 'endpoint' and scope_id = :scope_id";
        };
    }

    static String sql(MetricScope scope) {
        return "with cut as (select least(:fine_cut, coalesce((select max(hour) from s_system.resource_usage_hourly)"
                + " + interval '1 hour', '-infinity'::timestamptz)) as c),"
                + " ticks as ("
                + " select at, sum(cpu_millicores) as cpu, sum(memory_bytes) as memory"
                + " from s_system.resource_usage"
                + " where tenant_id = :tenant_id and " + filter(scope) + " and at >= :from and at <= :to"
                + " and at >= (select c from cut)"
                + " group by at),"
                + " points as ("
                + " select date_bin(make_interval(secs => :step), at, :from) as bucket, count(*) as samples,"
                + " sum(cpu) as cpu, sum(memory) as memory, false as hourly"
                + " from ticks group by 1"
                + " union all"
                + " select case when :step <= 3600 then greatest(hour, :from)"
                + " else date_bin(make_interval(secs => :step), greatest(hour, :from), :from) end,"
                + " samples, cpu_millicores_sum, memory_bytes_sum, true"
                + " from s_system.resource_usage_hourly"
                + " where tenant_id = :tenant_id and scope_kind = :scope_kind and scope_id = :scope_key"
                + " and hour > :from - interval '1 hour' and hour <= :to and hour < (select c from cut))"
                + " select bucket, sum(cpu) / sum(samples) as cpu, sum(memory) / sum(samples) as memory, bool_or(hourly) as hourly"
                + " from points group by bucket order by bucket";
    }

    Flux<Metric> series(Tenant tenant, MetricScope scope, String metric, Instant from, Instant to) {
        String name = ResourceMetrics.require(metric);
        Duration step = ResourceMetrics.step(from, to, this.samplingInterval);
        Instant fineCut = floorHour(this.instantFactory.now().minus(this.fineRetention));
        DatabaseClient.GenericExecuteSpec spec = this.databaseClient.sql(sql(scope))
                .bind("tenant_id", tenant.getId())
                .bind("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                .bind("to", OffsetDateTime.ofInstant(to, ZoneOffset.UTC))
                .bind("step", (double) step.toSeconds())
                .bind("fine_cut", OffsetDateTime.ofInstant(fineCut, ZoneOffset.UTC))
                .bind("scope_kind", scopeKind(scope))
                .bind("scope_key", scopeKey(scope));
        if (scope.kind() != MetricScope.Kind.TENANT) {
            spec = spec.bind("scope_id", scope.id());
        }
        return spec.map((row, meta) -> {
                    Instant at = row.get("bucket", Instant.class);
                    Number cpu = row.get("cpu", Number.class);
                    Number memory = row.get("memory", Number.class);
                    Boolean hourly = row.get("hourly", Boolean.class);
                    double value = ResourceMetrics.CPU.equals(name)
                            ? (cpu == null ? 0d : cpu.doubleValue() / 1000d)
                            : (memory == null ? 0d : memory.doubleValue() / MIB);
                    return new Metric(at, Math.round(value * 1000d) / 1000d, Boolean.TRUE.equals(hourly) ? Metric.HOUR : null);
                })
                .all();
    }

    @Override
    public boolean isSupported(Tenant tenant) {
        return true;
    }

    @Override
    public Flux<Metric> getMetricsForTenant(Tenant tenant, String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.tenant(), metric, from, to);
    }

    @Override
    public Flux<Metric> getMetricsForJob(Tenant tenant, Job job, String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.job(job.getId()), metric, from, to);
    }

    @Override
    public Flux<Metric> getMetricsForRun(Tenant tenant, Job job, JobRun jobRun, Infrastructure infrastructure,
                                         String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.run(jobRun.getId()), metric, from, to);
    }

    @Override
    public Flux<Metric> getMetricsForProject(Tenant tenant, Project project, String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.project(project.getId()), metric, from, to);
    }

    @Override
    public Flux<Metric> getMetricsForWorkspace(Tenant tenant, Workspace workspace, String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.workspace(workspace.getId()), metric, from, to);
    }

    @Override
    public Flux<Metric> getMetricsForEndpoint(Tenant tenant, Project project, Endpoint endpoint, String metric, Instant from, Instant to) {
        return series(tenant, MetricScope.endpoint(endpoint.getId()), metric, from, to);
    }

    // --- consommation mesurée (ADR 0089, taux d'utilisation) -----------------------------------

    /**
     * La consommation de chaque périmètre, en une instruction : les périmètres arrivent en tableaux liés
     * ({@code unnest … with ordinality}, jamais concaténés), relevés fins après la coupure, cumul horaire avant — la
     * même coupure que {@link #sql}. Les sommes sont celles des LIGNES de pod (le cumul horaire somme déjà les pods de
     * chaque relevé) : multipliées par le pas, elles donnent des cœurs-secondes et des octets-secondes. Une borne
     * {@code from} dans une heure cumulée prend l'heure entière : à moins de 7 jours, le relevé fin est exact ; au-delà,
     * le grain est l'heure.
     */
    static final String CONSUMPTION = """
            with cut as (select least(:fine_cut, coalesce((select max(hour) from s_system.resource_usage_hourly)
                    + interval '1 hour', '-infinity'::timestamptz)) as c),
            s as (select u.n, u.kind, u.id, u.f, u.t
                  from unnest(cast(:kinds as text[]), cast(:ids as text[]), cast(cast(:froms as text[]) as timestamptz[]),
                              cast(cast(:tos as text[]) as timestamptz[])) with ordinality as u(kind, id, f, t, n)),
            m as (
                select s.n, count(*)::bigint as samples, sum(r.cpu_millicores)::numeric as cpu, sum(r.memory_bytes)::numeric as memory
                from s join s_system.resource_usage r on r.tenant_id = :tenant_id and r.scope_type = s.kind and r.scope_id = s.id
                    and r.at >= s.f and r.at < s.t and r.at >= (select c from cut)
                group by s.n
                union all
                select s.n, sum(h.samples)::bigint, sum(h.cpu_millicores_sum)::numeric, sum(h.memory_bytes_sum)::numeric
                from s join s_system.resource_usage_hourly h on h.tenant_id = :tenant_id and h.scope_kind = s.kind
                    and h.scope_id = s.id and h.hour >= date_trunc('hour', s.f) and h.hour < s.t and h.hour < (select c from cut)
                group by s.n)
            select n, sum(samples) as samples, sum(cpu) as cpu, sum(memory) as memory from m group by n""";

    private static final double GIB = 1024d * 1024d * 1024d;

    @Override
    public Mono<List<graal.systems.system.MeasuredConsumption>> getConsumption(Tenant tenant, List<graal.systems.system.MeasuredScope> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return Mono.just(List.of());
        }
        int size = scopes.size();
        String[] kinds = new String[size];
        String[] ids = new String[size];
        String[] froms = new String[size];
        String[] tos = new String[size];
        for (int i = 0; i < size; i++) {
            graal.systems.system.MeasuredScope scope = scopes.get(i);
            kinds[i] = scope.kind();
            ids[i] = scope.id();
            froms[i] = scope.from() == null ? "-infinity" : scope.from().toString();
            tos[i] = scope.to() == null ? "infinity" : scope.to().toString();
        }
        double seconds = this.samplingInterval.toMillis() / 1000d;
        Instant fineCut = floorHour(this.instantFactory.now().minus(this.fineRetention));
        return this.databaseClient.sql(CONSUMPTION)
                .bind("tenant_id", tenant.getId())
                .bind("fine_cut", OffsetDateTime.ofInstant(fineCut, ZoneOffset.UTC))
                .bind("kinds", kinds)
                .bind("ids", ids)
                .bind("froms", froms)
                .bind("tos", tos)
                .map((row, meta) -> {
                    Number n = row.get("n", Number.class);
                    Number samples = row.get("samples", Number.class);
                    Number cpu = row.get("cpu", Number.class);
                    Number memory = row.get("memory", Number.class);
                    return java.util.Map.entry(n.intValue() - 1, new graal.systems.system.MeasuredConsumption(
                            samples == null ? 0 : samples.longValue(),
                            cpu == null ? 0d : cpu.doubleValue() * seconds / 1000d / 3600d,
                            memory == null ? 0d : memory.doubleValue() * seconds / GIB / 3600d));
                })
                .all()
                .collectList()
                .map(rows -> {
                    List<graal.systems.system.MeasuredConsumption> result =
                            new java.util.ArrayList<>(java.util.Collections.nCopies(size, graal.systems.system.MeasuredConsumption.NONE));
                    rows.forEach(e -> result.set(e.getKey(), e.getValue()));
                    return result;
                });
    }

    // --- écriture (ResourceUsageSampler) ---------------------------------------------------------

    @Override
    public Mono<Long> saveSamples(List<ResourceUsageSample> samples) {
        if (samples == null || samples.isEmpty()) {
            return Mono.just(0L);
        }
        return Flux.fromIterable(samples)
                .concatMap(sample -> this.databaseClient.sql("""
                                insert into s_system.resource_usage(tenant_id, scope_type, scope_id, project_id, job_id, pod, at,
                                    cpu_millicores, memory_bytes)
                                values (:tenant_id, :scope_type, :scope_id, :project_id, :job_id, :pod, :at, :cpu, :memory)
                                on conflict do nothing""")
                        .bind("tenant_id", sample.tenantId())
                        .bind("scope_type", sample.scopeType())
                        .bind("scope_id", sample.scopeId())
                        .bind("project_id", fromOrEmpty(sample.projectId(), String.class))
                        .bind("job_id", fromOrEmpty(sample.jobId(), String.class))
                        .bind("pod", sample.pod())
                        .bind("at", OffsetDateTime.ofInstant(sample.at(), ZoneOffset.UTC))
                        .bind("cpu", sample.cpuMillicores())
                        .bind("memory", sample.memoryBytes())
                        .fetch()
                        .rowsUpdated())
                .reduce(0L, Long::sum);
    }

    // --- cumul horaire et rétention (ResourceUsageRetention) -------------------------------------

    @Override
    public Mono<Instant> rolledUpUntil() {
        return this.databaseClient.sql("select max(hour) + interval '1 hour' as rolled_until from s_system.resource_usage_hourly")
                .map((row, meta) -> Optional.ofNullable(row.get("rolled_until", Instant.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    @Override
    public Mono<Instant> firstSampleSince(Instant from) {
        return this.databaseClient.sql("select min(at) as first_at from s_system.resource_usage where at >= :from")
                .bind("from", OffsetDateTime.ofInstant(from, ZoneOffset.UTC))
                .map((row, meta) -> Optional.ofNullable(row.get("first_at", Instant.class)))
                .one()
                .flatMap(Mono::justOrEmpty);
    }

    /**
     * Le cumul d'une heure, en une instruction. Deux temps, comme la lecture : la somme des pods à
     * chaque relevé, pour chaque niveau de périmètre ({@code grouping sets}), puis, par périmètre, le
     * nombre de ces relevés, leur somme et leur maximum. Le niveau {@code job} ne compte que les pods
     * de RUN, comme le filtre de lecture ({@code scope_type = 'run' and job_id = …}) ; un
     * {@code project_id} ou un {@code job_id} absent ne fait pas de ligne.
     */
    static final String ROLL_UP_HOUR = """
            insert into s_system.resource_usage_hourly(tenant_id, scope_kind, scope_id, hour, samples,
                cpu_millicores_sum, cpu_millicores_max, memory_bytes_sum, memory_bytes_max)
            select tenant_id, scope_kind, scope_key, :hour, count(*)::int,
                sum(cpu)::bigint, max(cpu)::bigint, sum(memory)::bigint, max(memory)::bigint
            from (
                select tenant_id,
                    case when grouping(scope_id) = 0 then scope_type
                         when grouping(run_job_id) = 0 then 'job'
                         when grouping(project_id) = 0 then 'project'
                         else 'tenant' end as scope_kind,
                    case when grouping(scope_id) = 0 then scope_id
                         when grouping(run_job_id) = 0 then run_job_id
                         when grouping(project_id) = 0 then project_id
                         else '' end as scope_key,
                    at, sum(cpu_millicores) as cpu, sum(memory_bytes) as memory
                from (
                    select tenant_id, scope_type, scope_id, project_id,
                        case when scope_type = 'run' then job_id end as run_job_id,
                        at, cpu_millicores, memory_bytes
                    from s_system.resource_usage
                    where at >= :hour and at < :end
                ) r
                group by grouping sets ((tenant_id, scope_type, scope_id, at), (tenant_id, run_job_id, at),
                                        (tenant_id, project_id, at), (tenant_id, at))
            ) t
            where scope_key is not null
            group by tenant_id, scope_kind, scope_key
            on conflict (tenant_id, scope_kind, scope_id, hour) do update set
                samples = excluded.samples,
                cpu_millicores_sum = excluded.cpu_millicores_sum,
                cpu_millicores_max = excluded.cpu_millicores_max,
                memory_bytes_sum = excluded.memory_bytes_sum,
                memory_bytes_max = excluded.memory_bytes_max""";

    @Override
    public Mono<Long> rollUpHour(Instant hour) {
        Instant start = floorHour(hour);
        return this.databaseClient.sql(ROLL_UP_HOUR)
                .bind("hour", OffsetDateTime.ofInstant(start, ZoneOffset.UTC))
                .bind("end", OffsetDateTime.ofInstant(start.plus(HOUR), ZoneOffset.UTC))
                .fetch()
                .rowsUpdated();
    }

    @Override
    public Mono<Long> purgeSamplesBefore(Instant before, int limit) {
        return this.databaseClient.sql("delete from s_system.resource_usage where ctid in"
                        + " (select ctid from s_system.resource_usage where at < :before limit :limit)")
                .bind("before", OffsetDateTime.ofInstant(before, ZoneOffset.UTC))
                .bind("limit", Math.max(1, limit))
                .fetch()
                .rowsUpdated();
    }

    @Override
    public Mono<Long> purgeHourlyBefore(Instant before, int limit) {
        return this.databaseClient.sql("delete from s_system.resource_usage_hourly where ctid in"
                        + " (select ctid from s_system.resource_usage_hourly where hour < :before limit :limit)")
                .bind("before", OffsetDateTime.ofInstant(before, ZoneOffset.UTC))
                .bind("limit", Math.max(1, limit))
                .fetch()
                .rowsUpdated();
    }
}

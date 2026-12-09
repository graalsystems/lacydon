package graal.systems.system.api;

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
import tools.jackson.databind.node.ObjectNode;
import com.github.fge.jsonpatch.JsonPatch;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.audit.AuditTrail;
import graal.systems.system.ExternalRefs;
import graal.systems.system.IdempotencyKeys;
import graal.systems.system.IdempotentCreation;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.LowCodeCredentials;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.adapter.SlaRepositoryAdapter;
import graal.systems.system.port.RunStatsInputPort;
import graal.systems.system.port.IdempotentCreationInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LoggingManagerInputPort;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.core.SharedErrorCodes;
import graal.systems.core.date.InstantFactory;
import graal.systems.rest.JsonUtils;
import graal.systems.rest.PageUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import graal.systems.system.LogCursor;
import graal.systems.system.LogStreamEvent;
import org.springframework.http.codec.ServerSentEvent;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import static graal.systems.system.api.Constants.DATA_ERROR;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class JobHandler {

    private final JobManagerInputPort jobManagerInputPort;
    private final LoggingManagerInputPort loggingManagerInputPort;
    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final RunStatsInputPort runStatsEnricher;
    private final MetricManagerInputPort metricManagerInputPort;
    private final InstantFactory instantFactory;
    private final ObjectMapper objectMapper;
    /** Lot L4 : le journal et le rapport d'exécution conservés d'un run. */
    private final graal.systems.system.port.RunRetentionManagerInputPort runRetentionManagerInputPort;
    private final LogStreamLimits logStreamLimits = new LogStreamLimits();
    private final graal.systems.system.port.NotificationManagerInputPort notificationManagerInputPort;
    private final IdempotentCreationInputPort idempotentCreationInputPort;

    /**
     * {@code GET /jobs/{jobId}/notification-deliveries} (2026-10-19) : les derniers envois d'alertes du
     * job, du plus récent au plus ancien. Le droit est celui de LIRE le job (relu sous ce droit).
     */
    public Mono<ServerResponse> findNotificationDeliveries(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(job -> this.notificationManagerInputPort.findDeliveries(tenant, "job", job.getId()).collectList()
                                        .flatMap(deliveries -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(deliveries)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    /** {@code graal.logs.streams{outcome}} et {@code graal.logs.streams.open} ; facultatif. */
    private MeterRegistry meterRegistry = GraalMeter.noop();

    @Autowired(required = false)
    public void setMeterRegistry(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        GraalMeter.LOGS_STREAMS_OPEN.gauge(meterRegistry, this.logStreamLimits, LogStreamLimits::open);
    }

    /** Publié avant l'arrêt gracieux du serveur : les journaux en direct reprennent sur une autre réplique. */
    @EventListener(ContextClosedEvent.class)
    void closeLogStreams() {
        this.logStreamLimits.close();
    }

    public Mono<ServerResponse> findJobByJobId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_JOB)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    public Mono<ServerResponse> findJobs(ServerRequest request) {
        Optional<String> type = request.queryParam("type");
        Pageable pageRequest = PageUtils.getPageable(request);
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobs(tenant, type, pageRequest)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_JOB)
                                        .bodyValue(m)));
    }

    public Mono<ServerResponse> deleteJobByJobId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.deleteJobByJobId(tenant, jobId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    public Mono<ServerResponse> createRunForJob(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        Optional<String> key;
        try {
            key = IdempotencyKeys.parse(request.headers().header(IdempotencyKeys.HEADER));
        } catch (InternalException invalid) {
            return Mono.error(invalid);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        request.bodyToMono(JobRun.class)
                                .flatMap(r -> {
                                    // Bornée avant tout, la référence externe est aussi notée pour la ligne d'audit de la création.
                                    ExternalRefs.check(r.getExternalRef());
                                    return AuditTrail.markExternalRef(r.getExternalRef())
                                            .then(key.isPresent()
                                                    ? idempotentRun(request, tenant, jobId, key.get(), r)
                                                    : this.jobManagerInputPort.createRunForJob(tenant, jobId, r)
                                                    .flatMap(m -> ServerResponse.created(request.uriBuilder().pathSegment(m.getId()).build())
                                                            .contentType(Constants.DATA_JOB_RUN)
                                                            .bodyValue(forReading(m))));
                                })
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    private Mono<ServerResponse> createdRun(ServerRequest request, JobRun run) {
        return ServerResponse.created(request.uriBuilder().pathSegment(run.getId()).build())
                .contentType(Constants.DATA_JOB_RUN)
                .bodyValue(forReading(run));
    }

    /**
     * {@code Idempotency-Key} : la clé est réservée AVANT le lancement ; un rejeu rend le run déjà créé (200, {@code
     * Idempotent-Replayed: true}, état COURANT du run) au lieu d'en lancer un second. La clé désigne (job, référence externe).
     */
    private Mono<ServerResponse> idempotentRun(ServerRequest request, Tenant tenant, String jobId, String key, JobRun run) {
        String fingerprint = IdempotencyKeys.fingerprint(jobId, run.getExternalRef());
        return IdempotentHandling.principal().flatMap(principal ->
                this.idempotentCreationInputPort.execute(tenant, principal, "createRunForJob", key, fingerprint,
                                id -> this.jobManagerInputPort.createRunForJob(tenant, jobId, run),
                                id -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, id))
                        .flatMap(outcome -> switch (outcome) {
                            case IdempotentCreation.Outcome.Created<JobRun> created -> createdRun(request, created.value());
                            case IdempotentCreation.Outcome.Replayed<JobRun> replayed ->
                                    IdempotentHandling.replayed(ServerResponse.ok()
                                                    .location(request.uriBuilder().pathSegment(replayed.value().getId()).build())
                                                    .contentType(Constants.DATA_JOB_RUN))
                                            .bodyValue(forReading(replayed.value()));
                            case IdempotentCreation.Outcome.InProgress<JobRun> pending ->
                                    IdempotentHandling.inProgress(pending.retryAfterSeconds());
                        }));
    }

    public Mono<ServerResponse> findRunsByJobId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        Optional<String> externalRef;
        try {
            externalRef = ExternalRefs.filter(request.queryParam("external_ref"));
        } catch (InternalException invalid) {
            return Mono.error(invalid);
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findRunsByJobId(tenant, jobId)
                                // `?external_ref=` : les runs d'un job ne sont pas paginés, le filtre se fait ici.
                                .filter(run -> externalRef.isEmpty() || externalRef.get().equals(run.getExternalRef()))
                                .map(this::forReading)
                                .collectList()
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_JOB_RUN)
                                        .bodyValue(m))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    public Mono<ServerResponse> findRunByJobIdAndRunId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                .flatMap(m -> ServerResponse.ok()
                                        .contentType(Constants.DATA_JOB_RUN)
                                        .bodyValue(forReading(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                ));
    }

    public Mono<ServerResponse> deleteRunByJobIdAndRunId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.deleteRunByJobIdAndRunId(tenant, jobId, runId)
                                .flatMap(m -> ServerResponse.accepted().build())
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                ));
    }

    public Mono<ServerResponse> getLogs(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");

        String cursor = request.queryParam("cursor").orElse(null);

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r -> this.loggingManagerInputPort.getLogs(tenant, j, r, cursor)
                                                .flatMap(e -> {
                                                    ServerResponse.BodyBuilder ok = ServerResponse.ok();
                                                    if (StringUtils.isNotEmpty(e.getCursor())) {
                                                        ok = ok.header("X-Cursor", e.getCursor());
                                                    }
                                                    return ok.contentType(Constants.DATA_LOG)
                                                            .bodyValue(e.getLogs());
                                                }))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    /**
     * Lot L4 : {@code GET /jobs/{id}/runs/{id}/report}, le rapport d'exécution déclaré par le run, quel que
     * soit son outil ({@link graal.systems.system.RunReport}). Même droit que {@code getLogs} (lecture du job et
     * du run, vérifiée par les deux lectures AVANT d'ouvrir le rapport). Un run sans rapport rend 200 et des
     * listes vides ; 404 seulement pour le job ou le run absent.
     */
    public Mono<ServerResponse> getRunReport(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r -> this.runRetentionManagerInputPort.findReport(tenant, r)
                                                .flatMap(results -> ServerResponse.ok()
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .bodyValue(results)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    /**
     * ADR 0111 : {@code GET /jobs/{id}/runs/{id}/measures}, les mesures du run (posées par la plateforme et déclarées
     * par lui). Même droit que {@code getRunReport} : la lecture du job et du run précède l'ouverture des mesures.
     */
    public Mono<ServerResponse> getRunMeasures(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r -> this.runRetentionManagerInputPort.findRunMeasures(tenant, r)
                                                .flatMap(body -> ServerResponse.ok()
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .bodyValue(body)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(Constants.DATA_ERROR)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        )
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    /** ADR 0111 : {@code GET /jobs/{id}/measures}, les noms de mesure connus du job. Droit : lire le job. */
    public Mono<ServerResponse> getJobMeasureNames(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.runRetentionManagerInputPort.findMeasureNames(tenant, jobId)
                                        .flatMap(body -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(body)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    /**
     * ADR 0111 : {@code GET /jobs/{id}/measures/{name}?from&to}, la série d'une mesure : un point par run, 500 au plus,
     * les plus récents, du plus ancien au plus récent. {@code from} et {@code to} : instants ISO 8601, facultatifs.
     */
    public Mono<ServerResponse> getJobMeasureSeries(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String name = request.pathVariable("name");
        Instant from;
        Instant to;
        try {
            from = request.queryParam("from").filter(StringUtils::isNotBlank).map(Instant::parse).orElse(null);
        } catch (java.time.format.DateTimeParseException e) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("from", "instant", request.queryParam("from").orElse("")));
        }
        try {
            to = request.queryParam("to").filter(StringUtils::isNotBlank).map(Instant::parse).orElse(null);
        } catch (java.time.format.DateTimeParseException e) {
            return Mono.error(SharedErrorCodes.WRONG_TYPE_PARAMETER.wrapAsException("to", "instant", request.queryParam("to").orElse("")));
        }
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.runRetentionManagerInputPort.findMeasureSeries(tenant, jobId, name, from, to)
                                        .flatMap(body -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(body)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    /**
     * {@code GET /jobs/{id}/runs/{id}/logs/stream} : le journal en direct, en SSE. Tout ce qui peut
     * échouer (job, run, droit, curseur, plafond) est vérifié AVANT le premier octet, pour répondre un
     * statut nommé et non un flux vide. Le curseur vient de {@code Last-Event-ID} (reconnexion
     * automatique) ou, à défaut, de {@code ?cursor}.
     */
    public Mono<ServerResponse> streamLogs(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        String cursor = Optional.ofNullable(request.headers().firstHeader("Last-Event-ID")).filter(StringUtils::isNotBlank)
                .orElse(request.queryParam("cursor").orElse(null));
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> invalidCursor(cursor).orElseGet(() -> this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                        .flatMap(job -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                .flatMap(run -> request.principal().map(java.security.Principal::getName).defaultIfEmpty("")
                                        .flatMap(user -> {
                                            Optional<LogStreamLimits.Lease> lease = this.logStreamLimits.acquire(String.valueOf(tenant.getId()), user);
                                            GraalMeter.LOGS_STREAMS.counter(this.meterRegistry, lease.isEmpty() ? "rejected" : "opened").increment();
                                            if (lease.isEmpty()) {
                                                return ServerResponse.status(HttpStatus.TOO_MANY_REQUESTS)
                                                        .header("Retry-After", "10")
                                                        .contentType(Constants.DATA_ERROR)
                                                        .bodyValue(StandardErrorCodes.LOG_STREAM_LIMIT.getError(this.logStreamLimits.describe()));
                                            }
                                            Flux<ServerSentEvent<Object>> events = this.loggingManagerInputPort.streamLogs(tenant, job, run, cursor)
                                                    .map(JobHandler::sse)
                                                    // Au-delà, le serveur ferme sans « end » : le client se reconnecte avec
                                                    // Last-Event-ID. Borne aussi la vie d'un droit retiré pendant le flux.
                                                    .take(LogStreamLimits.MAX_DURATION)
                                                    .takeUntilOther(this.logStreamLimits.closing())
                                                    .share();
                                            return ServerResponse.ok()
                                                    .contentType(MediaType.TEXT_EVENT_STREAM)
                                                    .header("Cache-Control", "no-cache")
                                                    .header("X-Accel-Buffering", "no")
                                                    .body(Flux.merge(
                                                                    events,
                                                                    Mono.just(ServerSentEvent.builder().comment("connected").build()),
                                                                    // Le keep-alive s'arrête avec le journal (fin du run ou durée maximale).
                                                                    Flux.interval(Duration.ofSeconds(20)).map(i -> ServerSentEvent.builder().comment("keep-alive").build())
                                                                            .takeUntilOther(events.then()))
                                                            .doFinally(signal -> lease.get().release()),
                                                            ServerSentEvent.class);
                                        }))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId)))));
    }

    /**
     * {@code GET /jobs/{id}/runs/{id}/logs/download} : le journal ENTIER du run, en texte, construit
     * par le serveur (archive, sinon Kubernetes) — la console téléchargeait les lignes déjà chargées.
     */
    public Mono<ServerResponse> downloadLogs(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant -> this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                        .flatMap(job -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                .flatMap(run -> this.loggingManagerInputPort.fullLog(tenant, job, run)
                                        .defaultIfEmpty(java.util.List.of())
                                        .flatMap(entries -> ServerResponse.ok()
                                                .contentType(new MediaType(MediaType.TEXT_PLAIN, java.nio.charset.StandardCharsets.UTF_8))
                                                .header("Content-Disposition", "attachment; filename=\"run-" + runId.replaceAll("[^A-Za-z0-9_.-]", "_") + ".log\"")
                                                .bodyValue(asText(entries))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))))
                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                .contentType(Constants.DATA_ERROR)
                                .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))));
    }

    /** Une ligne par entrée : {@code <horodatage> [source] message} (la source seulement s'il y en a plusieurs). */
    static String asText(java.util.List<graal.systems.system.LogEntry> entries) {
        boolean sources = entries.stream().map(graal.systems.system.LogEntry::getSource).distinct().count() > 1;
        StringBuilder text = new StringBuilder();
        for (graal.systems.system.LogEntry entry : entries) {
            text.append(entry.getAt()).append(' ');
            if (sources) {
                text.append('[').append(entry.getSource()).append("] ");
            }
            text.append(entry.getMessage()).append('\n');
        }
        return text.toString();
    }

    private static Optional<Mono<ServerResponse>> invalidCursor(String cursor) {
        try {
            LogCursor.parse(cursor);
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.of(ServerResponse.badRequest().contentType(Constants.DATA_ERROR)
                    .bodyValue(StandardErrorCodes.INVALID_LOG_CURSOR.getError(String.valueOf(e.getMessage()))));
        }
    }

    private static ServerSentEvent<Object> sse(LogStreamEvent event) {
        ServerSentEvent.Builder<Object> builder = ServerSentEvent.builder(event.data()).event(event.type());
        return event.id() == null ? builder.build() : builder.id(event.id()).build();
    }

    public Mono<ServerResponse> getFiles(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.getFiles(tenant, jobId, runId)
                                .collectList()
                                .flatMap(files -> ServerResponse.ok()
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(files))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                ));
    }

    public Mono<ServerResponse> getFile(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");
        String filename = request.pathVariable("filename");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.getFile(tenant, jobId, runId, filename)
                                .flatMap(content -> ServerResponse.ok()
                                        .contentType(MediaType.parseMediaType(content.getFirst()))
                                        .bodyValue(content.getSecond()))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                ));
    }

    public Mono<ServerResponse> findStatsByJobId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.getStatsByJobId(tenant, j)
                                        .flatMap(m -> this.runStatsEnricher.enrich(tenant, SlaRepositoryAdapter.Kind.JOB, j.getId(), m,
                                                RunStatsInputPort.windowDays(request.queryParam("window_days"))))
                                        .flatMap(m -> ServerResponse.ok()
                                                .contentType(Constants.DATA_RUNSTATS)
                                                .bodyValue(m)))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(Constants.DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }

    public Mono<ServerResponse> findMetricsByJobIdAndRunId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");

        Instant from = request.queryParam("from").map(m -> Instant.parse(m)).orElse(this.instantFactory.now().minus(1, ChronoUnit.HOURS));
        Instant to = request.queryParam("to").map(m -> Instant.parse(m)).orElse(this.instantFactory.now());
        String metric = request.queryParam("metric").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("metric"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r -> this.metricManagerInputPort.getMetricsForRun(tenant, j, r, metric, from, to)
                                                .collectList()
                                                .flatMap(e -> ServerResponse.ok()
                                                        .contentType(MediaType.APPLICATION_JSON)
                                                        .bodyValue(e)))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        ))
                                // ADR 0053 : un job absent (ou d'un autre locataire) rendait 200 SANS corps.
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))));
    }

    public Mono<ServerResponse> findMetricsByJobId(ServerRequest request) {
        String jobId = request.pathVariable("job_id");

        Instant from = request.queryParam("from").map(m -> Instant.parse(m)).orElse(this.instantFactory.now().minus(1, ChronoUnit.HOURS));
        Instant to = request.queryParam("to").map(m -> Instant.parse(m)).orElse(this.instantFactory.now());
        String metric = request.queryParam("metric").orElseThrow(() -> SharedErrorCodes.MISSING_PARAMETER.wrapAsException("metric"));

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.metricManagerInputPort.getMetricsForJob(tenant, j, metric, from, to)
                                        .collectList()
                                        .flatMap(e -> ServerResponse.ok()
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(e))
                                )
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                )
                );
    }

    public Mono<ServerResponse> updateRun(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        String runId = request.pathVariable("run_id");

        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(j -> this.jobManagerInputPort.findRunByJobIdAndRunId(tenant, jobId, runId)
                                        .flatMap(r ->
                                                request.bodyToMono(JsonNode.class)
                                                        .map(JsonUtils::toJsonPatch)
                                                        .flatMap(p ->
                                                                this.jobManagerInputPort.updateRun(tenant, j, r, applyPatchToRun(p, r))
                                                                        .flatMap(e -> ServerResponse.ok()
                                                                                .contentType(Constants.DATA_JOB_RUN)
                                                                                .bodyValue(forReading(e)))))
                                        .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                                .contentType(MediaType.APPLICATION_JSON)
                                                .bodyValue(StandardErrorCodes.RUN_NOT_FOUND.getError(jobId, runId))
                                        ))
                                // 2026-10-03 (balayage des écritures) : un job inconnu laissait le Mono VIDE,
                                // et WebFlux répondait 200 sans corps à un PATCH qui n'avait rien écrit.
                                .switchIfEmpty(Mono.defer(() -> ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId)))));
    }

    /**
     * Un run tel que l'API le rend : sans les métadonnées {@code lowcode_*} du lancement (dette 36).
     * Retirées du JSON de la RÉPONSE, jamais de l'objet : il est celui du domaine, que le même
     * {@code ObjectMapper} écrit en base, et la définition figée doit y rester.
     */
    private JsonNode forReading(JobRun run) {
        JsonNode node = this.objectMapper.valueToTree(run);
        if (node.get("metadata") instanceof ObjectNode metadata) {
            LowCodeCredentials.RUN_KEYS.forEach(metadata::remove);
        }
        return node;
    }

    private JobRun applyPatchToRun(JsonPatch patch, JobRun targetJobRun) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetJobRun, JobRun.class);
    }

    private Job applyPatchToJob(JsonPatch patch, Job targetJob) {
        return JsonUtils.applyPatch(this.objectMapper, patch, targetJob, Job.class);
    }

    public Mono<ServerResponse> updateJob(ServerRequest request) {
        String jobId = request.pathVariable("job_id");
        return this.tenantWebArgumentResolver.getTenant(request)
                .flatMap(tenant ->
                        this.jobManagerInputPort.findJobByJobId(tenant, jobId)
                                .flatMap(job ->
                                        request.bodyToMono(JsonNode.class)
                                                .map(JsonUtils::toJsonPatch)
                                                .flatMap(p ->
                                                        this.jobManagerInputPort.updateJob(tenant, job, applyPatchToJob(p, job))
                                                                .flatMap(e -> ServerResponse.ok()
                                                                        .contentType(Constants.DATA_JOB)
                                                                        .bodyValue(e))))
                                .switchIfEmpty(ServerResponse.status(HttpStatus.NOT_FOUND)
                                        .contentType(DATA_ERROR)
                                        .bodyValue(StandardErrorCodes.JOB_NOT_FOUND.getError(jobId))
                                ));
    }
}

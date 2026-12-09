package graal.systems.ai.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.ai.AiException;
import graal.systems.ai.DriftReport;
import graal.systems.ai.InferenceSample;
import graal.systems.ai.adapter.DriftRepositoryAdapter;
import graal.systems.ai.port.DriftInputPort;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Le suivi de dérive (F7.5, note 3.7 du registre) : sur les entrées journalisées d'un endpoint, la fenêtre
 * COURANTE (24 h par défaut) comparée à une fenêtre de RÉFÉRENCE (les 7 jours qui la précèdent par
 * défaut), variable par variable ({@link DriftStatistics}). La prédiction compte comme une variable
 * ({@value #PREDICTION}). Droits : lire = {@code /endpoint/read} sur l'endpoint ou son projet ;
 * journaliser = {@code /endpoint/edit} sur l'un ou l'autre (le serving écrit sous l'identité de son
 * endpoint). Un endpoint que l'appelant ne lit pas est absent (404).
 */
@Service
public class DriftManager implements DriftInputPort {

    public static final String PREDICTION = "__prediction__";
    static final int MAX_BATCH = 1000;
    static final int MAX_WINDOW = 20_000;

    private final DriftRepositoryAdapter repository;
    private final RbacService rbac;
    private final int minSamples;
    private Clock clock = Clock.systemUTC();

    public DriftManager(DriftRepositoryAdapter repository, RbacService rbac, @Value("${graal.ai.drift.min-samples:30}") int minSamples) {
        this.repository = repository;
        this.rbac = rbac;
        this.minSamples = Math.max(2, minSamples);
    }

    void clock(Clock clock) {
        this.clock = clock;
    }

    private Mono<String> endpoint(Tenant tenant, String endpointId, String permission) {
        return this.repository.endpointProject(tenant.getId(), endpointId)
                .filterWhen(project -> this.rbac.hasAnyPermissions(tenant, List.of(
                        Scope.of("endpoint", endpointId, CommonActions.ENDPOINT_READ),
                        Scope.of("project", project, CommonActions.ENDPOINT_READ))))
                .switchIfEmpty(Mono.error(() -> AiException.notFound("ENDPOINT_NOT_FOUND", "Endpoint " + endpointId + " does not exist")))
                .filterWhen(project -> CommonActions.ENDPOINT_READ.equals(permission) ? Mono.just(true) : this.rbac.hasAnyPermissions(tenant, List.of(
                        Scope.of("endpoint", endpointId, permission), Scope.of("project", project, permission))))
                .switchIfEmpty(Mono.error(() -> AiException.forbidden("UNAUTHORIZED", "You need " + permission + " on endpoint " + endpointId)));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Mono<Long> addSamples(Tenant tenant, String endpointId, Map<String, Object> body) {
        return endpoint(tenant, endpointId, CommonActions.ENDPOINT_EDIT).flatMap(project -> {
            if (!(body.get("samples") instanceof List<?> raw) || raw.isEmpty()) {
                return Mono.error(AiException.badRequest("MISSING_PARAMETER", "samples must be a non-empty array"));
            }
            if (raw.size() > MAX_BATCH) {
                return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "at most " + MAX_BATCH + " samples per call"));
            }
            Instant now = this.clock.instant();
            List<InferenceSample> samples = new ArrayList<>();
            for (Object item : raw) {
                if (!(item instanceof Map<?, ?> map) || !(map.get("features") instanceof Map<?, ?> features)) {
                    return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "every sample needs a features object"));
                }
                Instant at = now;
                if (map.get("timestamp") instanceof String text) {
                    try {
                        at = Instant.parse(text);
                    } catch (DateTimeParseException e) {
                        return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "timestamp must be an ISO-8601 instant"));
                    }
                }
                samples.add(new InferenceSample(UUID.randomUUID().toString(), tenant.getId(), endpointId, project, at,
                        (Map<String, Object>) features, map.get("prediction")));
            }
            return this.repository.saveSamples(samples);
        });
    }

    @Override
    public Flux<InferenceSample> findSamples(Tenant tenant, String endpointId, int limit) {
        Instant now = this.clock.instant();
        return endpoint(tenant, endpointId, CommonActions.ENDPOINT_READ).flatMapMany(project ->
                this.repository.findSamples(tenant.getId(), endpointId, now.minus(Duration.ofDays(3650)), now.plusSeconds(1), Math.max(1, Math.min(limit, 1000))));
    }

    @Override
    public Mono<DriftReport> drift(Tenant tenant, String endpointId, Instant referenceFrom, Instant referenceTo, Instant currentFrom,
                                   Instant currentTo, Integer bins) {
        Instant now = this.clock.instant();
        Instant cTo = currentTo != null ? currentTo : now;
        Instant cFrom = currentFrom != null ? currentFrom : cTo.minus(Duration.ofDays(1));
        Instant rTo = referenceTo != null ? referenceTo : cFrom;
        Instant rFrom = referenceFrom != null ? referenceFrom : rTo.minus(Duration.ofDays(7));
        if (!cFrom.isBefore(cTo) || !rFrom.isBefore(rTo)) {
            return Mono.error(AiException.badRequest("WRONG_TYPE_PARAMETER", "every window must start before it ends"));
        }
        int classes = bins == null ? 10 : Math.max(2, Math.min(bins, 50));
        return endpoint(tenant, endpointId, CommonActions.ENDPOINT_READ).flatMap(project -> Mono.zip(
                        this.repository.findSamples(tenant.getId(), endpointId, rFrom, rTo, MAX_WINDOW).collectList(),
                        this.repository.findSamples(tenant.getId(), endpointId, cFrom, cTo, MAX_WINDOW).collectList()))
                .map(t -> report(endpointId, t.getT1(), t.getT2(), rFrom, rTo, cFrom, cTo, classes));
    }

    DriftReport report(String endpointId, List<InferenceSample> reference, List<InferenceSample> current, Instant rFrom, Instant rTo,
                       Instant cFrom, Instant cTo, int bins) {
        DriftReport.Window ref = new DriftReport.Window(rFrom, rTo, reference.size());
        DriftReport.Window cur = new DriftReport.Window(cFrom, cTo, current.size());
        if (reference.size() < this.minSamples || current.size() < this.minSamples) {
            return new DriftReport(endpointId, ref, cur, "insufficient_data", List.of(), this.minSamples);
        }
        Map<String, List<Object>> r = columns(reference);
        Map<String, List<Object>> c = columns(current);
        Set<String> names = new LinkedHashSet<>(r.keySet());
        names.addAll(c.keySet());
        List<DriftReport.Feature> features = new ArrayList<>();
        String overall = "stable";
        for (String name : names) {
            List<Object> rv = r.getOrDefault(name, List.of());
            List<Object> cv = c.getOrDefault(name, List.of());
            DriftReport.Feature feature;
            if (numeric(rv) && numeric(cv)) {
                double[] a = doubles(rv);
                double[] b = doubles(cv);
                double psi = DriftStatistics.psiNumeric(a, b, bins);
                double d = DriftStatistics.ks(a, b);
                feature = new DriftReport.Feature(name, "numeric", round(psi), round(d), round(DriftStatistics.ksPValue(d, a.length, b.length)),
                        DriftStatistics.status(psi), a.length, b.length);
            } else {
                double psi = DriftStatistics.psiCategorical(strings(rv), strings(cv));
                feature = new DriftReport.Feature(name, "categorical", round(psi), null, null, DriftStatistics.status(psi), rv.size(), cv.size());
            }
            features.add(feature);
            overall = worst(overall, feature.status());
        }
        return new DriftReport(endpointId, ref, cur, overall, features, this.minSamples);
    }

    static String worst(String a, String b) {
        List<String> order = List.of("stable", "warning", "drift");
        return order.indexOf(b) > order.indexOf(a) ? b : a;
    }

    static double round(double value) {
        return Math.round(value * 1e6) / 1e6;
    }

    static Map<String, List<Object>> columns(List<InferenceSample> samples) {
        Map<String, List<Object>> out = new LinkedHashMap<>();
        for (InferenceSample s : samples) {
            if (s.features() != null) {
                s.features().forEach((k, v) -> {
                    if (v != null && !(v instanceof Map) && !(v instanceof List)) {
                        out.computeIfAbsent(k, x -> new ArrayList<>()).add(v);
                    }
                });
            }
            if (s.prediction() != null && !(s.prediction() instanceof Map) && !(s.prediction() instanceof List)) {
                out.computeIfAbsent(PREDICTION, x -> new ArrayList<>()).add(s.prediction());
            }
        }
        return out;
    }

    static boolean numeric(List<Object> values) {
        return !values.isEmpty() && values.stream().allMatch(v -> v instanceof Number);
    }

    static double[] doubles(List<Object> values) {
        return values.stream().mapToDouble(v -> ((Number) v).doubleValue()).toArray();
    }

    static List<String> strings(List<Object> values) {
        return values.stream().map(String::valueOf).toList();
    }
}

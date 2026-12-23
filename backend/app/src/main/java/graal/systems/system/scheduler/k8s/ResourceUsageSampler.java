package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.core.metrics.GraalMeter;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.ResourceUsageSample;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.ResourceUsageRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.ContainerMetrics;
import io.fabric8.kubernetes.api.model.metrics.v1beta1.PodMetrics;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Sampling of the CPU and memory usage of the {@code graal-run} pods (ADR 0053): every
 * {@code graal.metrics.sampling.interval} (30 s), on the <strong>leader replica</strong> of run
 * watching (same PostgreSQL lock as {@link RunEventWatcher}: a single sample per step), for each
 * Kubernetes infrastructure of the platform tenant.
 *
 * <ul>
 *   <li><strong>Source</strong>: the {@code metrics.k8s.io/v1beta1} API ({@code PodMetrics}), served by
 *       metrics-server — bundled with k3s, standard on the platform's clusters. The
 *       {@code graal-scheduler} Role must grant {@code get, list} on {@code pods} of the
 *       {@code metrics.k8s.io} group. Without it (403) or without metrics-server (404), the sampler says so ONCE
 *       per infrastructure, at WARN level, and the series stay empty — nothing breaks.</li>
 *   <li><strong>Attribution</strong>: through the labels graal-api puts on its pods —
 *       {@code run_id} (+ {@code job_id}, {@code project_id}) for a run, {@code workspace_id} for a
 *       workspace, {@code endpoint_id} for an endpoint, always {@code tenant_id}. A pod without these
 *       labels is not sampled.</li>
 *   <li><strong>Retention</strong>: no longer here since 2026-10-19. The hourly rollup and the purge of
 *       fine samples ({@code graal.usage.retention.fine}, 7 days) then of the rollup
 *       ({@code graal.usage.retention.hourly}, 90 days) are the job of
 *       {@code ResourceUsageRetention}: a purge at a fixed time must never remove an hour
 *       that the rollup has not read yet.</li>
 * </ul>
 */
@Slf4j
@Service
public class ResourceUsageSampler {

    private final KubernetesClientFactory kubernetesClientFactory;
    private final NamespaceUtils namespaceUtils;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final InfrastructureRepositoryAdapter infrastructureRepositoryAdapter;
    private final ResourceUsageRepositoryAdapter resourceUsageRepositoryAdapter;
    private final LeaderElection leadership;
    private final boolean enabled;
    private final Duration interval;
    private final Clock clock;
    private final Counter samplesCounter;
    private final Counter failuresCounter;

    /** The infrastructures whose metrics API has already refused: one warning per infrastructure. */
    private final Map<String, String> warned = new ConcurrentHashMap<>();
    private ScheduledExecutorService scheduler;

    @Autowired
    public ResourceUsageSampler(KubernetesClientFactory kubernetesClientFactory,
                                NamespaceUtils namespaceUtils,
                                TenantRegistryAdapter tenantRegistryAdapter,
                                InfrastructureRepositoryAdapter infrastructureRepositoryAdapter,
                                ResourceUsageRepositoryAdapter resourceUsageRepositoryAdapter,
                                LeaderElection runEventWatcherLeadership,
                                ObjectProvider<MeterRegistry> meterRegistry,
                                @Value("${graal.metrics.sampling.enabled:true}") boolean enabled,
                                @Value("${graal.metrics.sampling.interval:PT30S}") Duration interval) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.namespaceUtils = namespaceUtils;
        this.tenantRegistryAdapter = tenantRegistryAdapter;
        this.infrastructureRepositoryAdapter = infrastructureRepositoryAdapter;
        this.resourceUsageRepositoryAdapter = resourceUsageRepositoryAdapter;
        this.leadership = runEventWatcherLeadership;
        this.enabled = enabled;
        this.interval = interval.compareTo(Duration.ofSeconds(5)) < 0 ? Duration.ofSeconds(5) : interval;
        this.clock = Clock.systemUTC();
        MeterRegistry registry = meterRegistry.getIfAvailable();
        this.samplesCounter = registry == null ? null : GraalMeter.METRICS_SAMPLES.counter(registry);
        this.failuresCounter = registry == null ? null : GraalMeter.METRICS_SAMPLING_FAILURES.counter(registry);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (!this.enabled) {
            log.warn("Pod usage sampling DISABLED (graal.metrics.sampling.enabled=false): the cpu and memory series will stay empty");
            return;
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "graal-usage-sampler");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(this::tick, this.interval.toSeconds(), this.interval.toSeconds(), TimeUnit.SECONDS);
        log.info("Pod usage sampling started: every {} s, on the leader replica", this.interval.toSeconds());
    }

    @PreDestroy
    public void stop() {
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
    }

    /** One step: sample, write. On the leader only. */
    void tick() {
        if (!this.leadership.isLeader()) {
            return;
        }
        try {
            Tenant admin = this.tenantRegistryAdapter.findTenantById(SharedConstants.ADMIN_TENANT).block(Duration.ofSeconds(30));
            if (admin == null) {
                return;
            }
            List<Infrastructure> infrastructures = this.infrastructureRepositoryAdapter.findInfrastructures(admin)
                    .filter(i -> i.getTarget() instanceof KubernetesTarget)
                    .collectList()
                    .block(Duration.ofSeconds(30));
            Instant at = truncate(this.clock.instant(), this.interval);
            for (Infrastructure infrastructure : infrastructures == null ? List.<Infrastructure>of() : infrastructures) {
                sample(infrastructure, at);
            }
        } catch (Exception e) {
            log.warn("Usage reading impossible on this step: {}", e.getMessage());
        }
    }

    private void sample(Infrastructure infrastructure, Instant at) {
        try {
            KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache((KubernetesTarget) infrastructure.getTarget())
                    .block(Duration.ofSeconds(30));
            if (client == null) {
                return;
            }
            // The namespace of THIS infrastructure (2026-10-23), otherwise the platform's.
            String namespace = this.namespaceUtils.getRunNamespace(null, (KubernetesTarget) infrastructure.getTarget());
            List<PodMetrics> metrics = client.top().pods().inNamespace(namespace).metrics().getItems();
            Map<String, Map<String, String>> labels = new HashMap<>();
            for (Pod pod : client.pods().inNamespace(namespace).withLabel(KubernetesUtils.TENANT_ID).list().getItems()) {
                labels.put(pod.getMetadata().getName(), pod.getMetadata().getLabels());
            }
            List<ResourceUsageSample> samples = samples(metrics, labels, at);
            Long written = this.resourceUsageRepositoryAdapter.saveSamples(samples).block(Duration.ofSeconds(60));
            if (this.samplesCounter != null && written != null) {
                this.samplesCounter.increment(written);
            }
            if (this.warned.remove(infrastructure.getId()) != null) {
                log.info("Usage reading restored on {}", infrastructure.getName());
            }
        } catch (KubernetesClientException e) {
            if (this.failuresCounter != null) {
                this.failuresCounter.increment();
            }
            String reason = e.getCode() == 403
                    ? "403: the graal-scheduler Role does not grant get/list on pods of the metrics.k8s.io group"
                    : e.getCode() == 404 ? "404: the metrics.k8s.io API is missing (metrics-server not installed)" : e.getMessage();
            if (this.warned.put(infrastructure.getId(), reason) == null) {
                log.warn("Usage reading impossible on {} — {}; the cpu and memory series will stay empty", infrastructure.getName(), reason);
            }
        }
    }

    static Instant truncate(Instant instant, Duration step) {
        long seconds = Math.max(1, step.toSeconds());
        return Instant.ofEpochSecond(instant.getEpochSecond() - Math.floorMod(instant.getEpochSecond(), seconds));
    }

    /**
     * The samples of one step: one per ATTRIBUTED pod (graal-api labels), the sum of its containers. The
     * labels are those of the pod (read separately: metrics-server does not always copy them).
     */
    static List<ResourceUsageSample> samples(List<PodMetrics> metrics, Map<String, Map<String, String>> podLabels, Instant at) {
        List<ResourceUsageSample> samples = new ArrayList<>();
        for (PodMetrics pod : metrics) {
            String name = pod.getMetadata().getName();
            Map<String, String> labels = Optional.ofNullable(podLabels.get(name))
                    .or(() -> Optional.ofNullable(pod.getMetadata().getLabels()))
                    .orElse(Map.of());
            String tenant = KubernetesUtils.tenantOf(labels);
            if (tenant == null || tenant.isBlank()) {
                continue;
            }
            String scopeType;
            String scopeId;
            if (labels.get(KubernetesUtils.RUN_ID) != null) {
                scopeType = ResourceUsageSample.RUN;
                scopeId = labels.get(KubernetesUtils.RUN_ID);
            } else if (labels.get(KubernetesUtils.ENDPOINT_ID) != null) {
                scopeType = ResourceUsageSample.ENDPOINT;
                scopeId = labels.get(KubernetesUtils.ENDPOINT_ID);
            } else if (labels.get(KubernetesUtils.WORKSPACE_ID) != null) {
                scopeType = ResourceUsageSample.WORKSPACE;
                scopeId = labels.get(KubernetesUtils.WORKSPACE_ID);
            } else {
                continue;
            }
            long cpu = 0;
            long memory = 0;
            for (ContainerMetrics container : pod.getContainers() == null ? List.<ContainerMetrics>of() : pod.getContainers()) {
                Map<String, Quantity> usage = container.getUsage() == null ? Map.of() : container.getUsage();
                cpu += millicores(usage.get("cpu"));
                memory += bytes(usage.get("memory"));
            }
            samples.add(new ResourceUsageSample(tenant, scopeType, scopeId, KubernetesUtils.projectOf(labels),
                    labels.get(KubernetesUtils.JOB_ID), name, at, cpu, memory));
        }
        return samples;
    }

    static long millicores(Quantity quantity) {
        if (quantity == null) {
            return 0;
        }
        BigDecimal cores = Quantity.getAmountInBytes(quantity);
        return cores.multiply(BigDecimal.valueOf(1000)).longValue();
    }

    static long bytes(Quantity quantity) {
        return quantity == null ? 0 : Quantity.getAmountInBytes(quantity).longValue();
    }
}

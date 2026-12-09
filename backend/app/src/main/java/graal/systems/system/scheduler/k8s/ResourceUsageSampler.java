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
 * Le relevé de l'usage CPU et mémoire des pods de {@code graal-run} (ADR 0053) : toutes les
 * {@code graal.metrics.sampling.interval} (30 s), sur la <strong>réplique leader</strong> du suivi des
 * runs (même verrou PostgreSQL que {@link RunEventWatcher} : un seul relevé par pas), pour chaque
 * infrastructure Kubernetes du locataire plateforme.
 *
 * <ul>
 *   <li><strong>Source</strong> : l'API {@code metrics.k8s.io/v1beta1} ({@code PodMetrics}), que sert
 *       metrics-server — embarqué par k3s, standard sur les clusters de la plateforme. Le Role
 *       {@code graal-scheduler} doit accorder {@code get, list} sur {@code pods} du groupe
 *       {@code metrics.k8s.io}. Sans lui (403) ou sans metrics-server (404), le relevé le dit UNE fois
 *       par infrastructure, au niveau WARN, et les séries restent vides — rien ne casse.</li>
 *   <li><strong>Rattachement</strong> : par les labels que graal-api pose sur ses pods —
 *       {@code run_id} (+ {@code job_id}, {@code project_id}) pour un run, {@code workspace_id} pour un
 *       espace, {@code endpoint_id} pour un endpoint, toujours {@code tenant_id}. Un pod sans ces
 *       labels n'est pas relevé.</li>
 *   <li><strong>Rétention</strong> : plus ici depuis le 2026-10-19. Le cumul horaire et la purge des
 *       relevés fins ({@code graal.usage.retention.fine}, 7 jours) puis du cumul
 *       ({@code graal.usage.retention.hourly}, 90 jours) sont l'affaire de
 *       {@code ResourceUsageRetention} : une purge à heure fixe ne doit jamais retirer une heure
 *       que le cumul n'a pas encore lue.</li>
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

    /** Les infrastructures dont l'API de métriques a déjà refusé : un avertissement par infrastructure. */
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
            log.warn("Relevé d'usage des pods COUPÉ (graal.metrics.sampling.enabled=false) : les séries cpu et memory resteront vides");
            return;
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "graal-usage-sampler");
            t.setDaemon(true);
            return t;
        });
        this.scheduler.scheduleWithFixedDelay(this::tick, this.interval.toSeconds(), this.interval.toSeconds(), TimeUnit.SECONDS);
        log.info("Relevé d'usage des pods démarré : toutes les {} s, sur la réplique leader", this.interval.toSeconds());
    }

    @PreDestroy
    public void stop() {
        if (this.scheduler != null) {
            this.scheduler.shutdownNow();
        }
    }

    /** Un pas : relever, écrire. Sur le leader seul. */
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
            log.warn("Relevé d'usage impossible ce pas : {}", e.getMessage());
        }
    }

    private void sample(Infrastructure infrastructure, Instant at) {
        try {
            KubernetesClient client = this.kubernetesClientFactory.getKubernetesClientFromCache((KubernetesTarget) infrastructure.getTarget())
                    .block(Duration.ofSeconds(30));
            if (client == null) {
                return;
            }
            // Le namespace de CETTE infrastructure (2026-10-23), sinon celui de la plateforme.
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
                log.info("Relevé d'usage rétabli sur {}", infrastructure.getName());
            }
        } catch (KubernetesClientException e) {
            if (this.failuresCounter != null) {
                this.failuresCounter.increment();
            }
            String reason = e.getCode() == 403
                    ? "403 : le Role graal-scheduler n'accorde pas get/list sur pods du groupe metrics.k8s.io"
                    : e.getCode() == 404 ? "404 : l'API metrics.k8s.io est absente (metrics-server non installé)" : e.getMessage();
            if (this.warned.put(infrastructure.getId(), reason) == null) {
                log.warn("Relevé d'usage impossible sur {} — {} ; les séries cpu et memory resteront vides", infrastructure.getName(), reason);
            }
        }
    }

    static Instant truncate(Instant instant, Duration step) {
        long seconds = Math.max(1, step.toSeconds());
        return Instant.ofEpochSecond(instant.getEpochSecond() - Math.floorMod(instant.getEpochSecond(), seconds));
    }

    /**
     * Les relevés d'un pas : un par pod RATTACHÉ (labels de graal-api), la somme de ses conteneurs. Les
     * labels sont ceux du pod (lus à part : metrics-server ne les recopie pas toujours).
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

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
import graal.systems.core.Tenant;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.port.RelayNamespacePort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The namespace where graal-api REACHES a served workload — workspace, kernel, endpoint, stream (2026-10-26):
 * that of its TRUSTED infrastructure ({@link NamespaceUtils#getRunNamespace(Tenant, KubernetesTarget)}),
 * otherwise {@code graal.run.namespace}. Before, these relays always targeted {@code graal.run.namespace}, and
 * a workload created in an infrastructure's namespace was reached by nothing ({@link RelayedWorkloads} refused
 * it).
 *
 * <p>Guards (review of 2026-10-26): an UNTRUSTED infrastructure (namespace chosen by a tenant) is
 * never followed — graal-api would carry its credentials there; nor the platform namespace, nor {@code kube-*},
 * nor a name that is not a DNS-1123 label. In these cases, and for an infrastructure not found (logged),
 * {@code graal.run.namespace}.</p>
 *
 * <p>Read from the repository, without the caller's permission: whoever queries an endpoint does not need to
 * read the infrastructure, and only the namespace name is used. Kept for {@value #TTL_SECONDS} s per (tenant,
 * infrastructure): the namespace of an infrastructure that carries workloads does not change (409 {@code
 * INFRASTRUCTURE_TARGET_IN_USE}), and inference or the cell do not add a query on every call.</p>
 */
@Slf4j
@Component
public class RelayNamespaces implements RelayNamespacePort {

    static final long TTL_SECONDS = 60;

    private final InfrastructureRepositoryAdapter infrastructures;
    private final NamespaceUtils namespaces;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(String namespace, Instant until) {
    }

    @Autowired
    public RelayNamespaces(InfrastructureRepositoryAdapter infrastructures, NamespaceUtils namespaces) {
        this(infrastructures, namespaces, Clock.systemUTC());
    }

    RelayNamespaces(InfrastructureRepositoryAdapter infrastructures, NamespaceUtils namespaces, Clock clock) {
        this.infrastructures = infrastructures;
        this.namespaces = namespaces;
        this.clock = clock;
    }

    @Override
    public Mono<String> of(Tenant tenant, String infrastructureId) {
        String platform = this.namespaces.getRunNamespace(tenant);
        if (StringUtils.isBlank(infrastructureId)) {
            return Mono.just(platform);
        }
        String key = tenant.getId() + ":" + infrastructureId;
        Instant now = this.clock.instant();
        Cached cached = this.cache.get(key);
        if (cached != null && cached.until().isAfter(now)) {
            return Mono.just(cached.namespace());
        }
        return this.infrastructures.findInfrastructureById(tenant, infrastructureId)
                .map(infrastructure -> followed(tenant, infrastructure, platform))
                .switchIfEmpty(Mono.fromSupplier(() -> {
                    log.warn("relay: infrastructure {} not found for tenant {}, falling back to {}", infrastructureId, tenant.getId(), platform);
                    return platform;
                }))
                .doOnNext(namespace -> {
                    if (this.cache.size() > 10_000) {
                        this.cache.clear();
                    }
                    this.cache.put(key, new Cached(namespace, now.plus(Duration.ofSeconds(TTL_SECONDS))));
                });
    }

    private String followed(Tenant tenant, Infrastructure infrastructure, String platform) {
        if (!infrastructure.isTrusted() || !(infrastructure.getTarget() instanceof KubernetesTarget target)) {
            return platform;
        }
        String namespace = this.namespaces.getRunNamespace(tenant, target);
        return NamespaceUtils.isValidNamespace(namespace) && !this.namespaces.isPlatformOrSystemNamespace(namespace) ? namespace : platform;
    }
}

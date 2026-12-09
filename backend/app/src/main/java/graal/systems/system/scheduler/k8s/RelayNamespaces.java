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
 * Le namespace où graal-api JOINT une charge servie — espace de travail, noyau, endpoint, flux (2026-10-26) :
 * celui de son infrastructure FIABLE ({@link NamespaceUtils#getRunNamespace(Tenant, KubernetesTarget)}), sinon
 * {@code graal.run.namespace}. Avant, ces relais visaient toujours {@code graal.run.namespace}, et une charge
 * créée dans le namespace d'une infrastructure n'était jointe par rien ({@link RelayedWorkloads} la refusait).
 *
 * <p>Gardes (revue du 2026-10-26) : une infrastructure NON fiable (namespace choisi par un locataire) n'est
 * jamais suivie — graal-api y porterait ses identifiants ; ni le namespace de la plateforme, ni {@code kube-*},
 * ni un nom qui n'est pas un label DNS-1123. Dans ces cas, et pour une infrastructure introuvable (journalisé),
 * {@code graal.run.namespace}.</p>
 *
 * <p>Lu au dépôt, sans droit de l'appelant : celui qui interroge un endpoint n'a pas à lire l'infrastructure, et
 * seul le nom du namespace sert. Gardé {@value #TTL_SECONDS} s par (locataire, infrastructure) : le namespace d'une
 * infrastructure qui porte des charges ne change pas (409 {@code INFRASTRUCTURE_TARGET_IN_USE}), et l'inférence ou
 * la cellule n'ajoutent pas une requête à chaque appel.</p>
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
                    log.warn("relais : infrastructure {} introuvable pour le locataire {}, repli sur {}", infrastructureId, tenant.getId(), platform);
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

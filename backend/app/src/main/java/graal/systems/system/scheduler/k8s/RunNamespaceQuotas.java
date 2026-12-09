package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.RunNamespaceQuota;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.RunNamespaceQuotaPort;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Le plafond CPU du namespace des runs, lu sur ses ResourceQuota (ADR 0089, page « Abonnement ») : {@code get, list}
 * sur {@code resourcequotas} du namespace, rien d'autre — la règle existe dans le Role du manifeste d'installation
 * ({@code deploy/install/graal-run-rbac.yaml}, pour {@code GET /capacity}) et dans le miroir k3d. Sur un cluster dont
 * le Role ne l'accorde pas, la lecture reçoit 403 : rendu {@link RunNamespaceQuota#FORBIDDEN}, jamais un Role ajouté
 * par graal (règle 4 du {@code CLAUDE.md} : c'est un geste d'infrastructure).
 *
 * <ul>
 *   <li><strong>Namespace</strong> : {@code graal.run.namespace} (celui de la plateforme) ;</li>
 *   <li><strong>Cluster</strong> : la première infrastructure Kubernetes du locataire plateforme qui lance ses charges
 *       dans ce namespace (comme {@code ResourceUsageSampler}) ;</li>
 *   <li><strong>Plafond</strong> : pour chaque ResourceQuota, sa clé CPU la plus stricte parmi {@code limits.cpu},
 *       {@code requests.cpu} et {@code cpu} (= {@code requests.cpu}) — les gabarits posent requests = limits ; puis le
 *       plus petit des ResourceQuota, chacun étant une contrainte. {@code status.hard}, à défaut {@code spec.hard} ;</li>
 *   <li><strong>Alloué maintenant</strong> : {@code status.used} de la clé qui borne.</li>
 * </ul>
 */
@Slf4j
@Component
public class RunNamespaceQuotas implements RunNamespaceQuotaPort {

    static final List<String> CPU_KEYS = List.of("limits.cpu", "requests.cpu", "cpu");

    private final KubernetesClientFactory kubernetesClientFactory;
    private final NamespaceUtils namespaceUtils;
    private final InfrastructureRepositoryAdapter infrastructures;
    private final TenantRegistryAdapter tenants;

    @Autowired
    public RunNamespaceQuotas(KubernetesClientFactory kubernetesClientFactory, NamespaceUtils namespaceUtils,
                              InfrastructureRepositoryAdapter infrastructures, TenantRegistryAdapter tenants) {
        this.kubernetesClientFactory = kubernetesClientFactory;
        this.namespaceUtils = namespaceUtils;
        this.infrastructures = infrastructures;
        this.tenants = tenants;
    }

    @Override
    public Mono<RunNamespaceQuota> read() {
        return this.tenants.findTenantById(SharedConstants.ADMIN_TENANT)
                .flatMap(admin -> {
                    String namespace = this.namespaceUtils.getRunNamespace(admin);
                    return this.infrastructures.findInfrastructures(admin)
                            .filter(i -> i.getTarget() instanceof KubernetesTarget target
                                    && namespace.equals(this.namespaceUtils.getRunNamespace(admin, target)))
                            .next()
                            .flatMap(infrastructure -> read(infrastructure, namespace))
                            .defaultIfEmpty(RunNamespaceQuota.unknown(namespace, RunNamespaceQuota.NO_INFRASTRUCTURE));
                })
                .switchIfEmpty(Mono.fromSupplier(() -> RunNamespaceQuota.unknown(
                        this.namespaceUtils.getRunNamespace(platformTenant()), RunNamespaceQuota.NO_INFRASTRUCTURE)))
                .onErrorResume(e -> {
                    log.warn("Quota du namespace des runs illisible : {}", e.toString());
                    return Mono.just(RunNamespaceQuota.unknown(this.namespaceUtils.getRunNamespace(platformTenant()), RunNamespaceQuota.ERROR));
                });
    }

    private static Tenant platformTenant() {
        Tenant tenant = new Tenant();
        tenant.setId(SharedConstants.ADMIN_TENANT);
        return tenant;
    }

    private Mono<RunNamespaceQuota> read(Infrastructure infrastructure, String namespace) {
        return this.kubernetesClientFactory.usingKubeClient((KubernetesTarget) infrastructure.getTarget(),
                        (KubernetesClient client) -> {
                            try {
                                return of(namespace, client.resourceQuotas().inNamespace(namespace).list().getItems());
                            } catch (KubernetesClientException e) {
                                if (e.getCode() == 403) {
                                    log.warn("Quota de {} : 403, le Role de graal-api n'accorde pas get/list sur resourcequotas", namespace);
                                    return RunNamespaceQuota.unknown(namespace, RunNamespaceQuota.FORBIDDEN);
                                }
                                throw e;
                            }
                        })
                .onErrorResume(e -> {
                    log.warn("Quota de {} illisible sur {} : {}", namespace, infrastructure.getName(), e.toString());
                    return Mono.just(RunNamespaceQuota.unknown(namespace, RunNamespaceQuota.ERROR));
                });
    }

    /** Le plafond CPU qui borne parmi ces ResourceQuota, et ce qu'il compte comme alloué. */
    static RunNamespaceQuota of(String namespace, List<ResourceQuota> quotas) {
        String boundKey = null;
        Double hard = null;
        Double used = null;
        for (ResourceQuota quota : quotas == null ? List.<ResourceQuota>of() : quotas) {
            Map<String, Quantity> hards = quota.getStatus() != null && quota.getStatus().getHard() != null
                    ? quota.getStatus().getHard()
                    : quota.getSpec() != null && quota.getSpec().getHard() != null ? quota.getSpec().getHard() : Map.of();
            Map<String, Quantity> useds = quota.getStatus() != null && quota.getStatus().getUsed() != null
                    ? quota.getStatus().getUsed() : Map.of();
            for (String key : CPU_KEYS) {
                Quantity q = hards.get(key);
                if (q == null) {
                    continue;
                }
                double value = Quantity.getAmountInBytes(q).doubleValue();
                if (hard == null || value < hard) {
                    hard = value;
                    boundKey = key;
                    Quantity u = useds.get(key);
                    used = u == null ? null : Quantity.getAmountInBytes(u).doubleValue();
                }
            }
        }
        if (hard == null) {
            return RunNamespaceQuota.unknown(namespace, RunNamespaceQuota.ABSENT);
        }
        return new RunNamespaceQuota(namespace, RunNamespaceQuota.OK, boundKey, hard, used);
    }
}

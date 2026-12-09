package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.InstanceSize;
import graal.systems.billing.MeasureRequest;
import graal.systems.billing.Measured;
import graal.systems.billing.RunQuota;
import graal.systems.billing.adapter.ResourceMeasureAdapter;
import graal.systems.core.Tenant;
import graal.systems.system.InstanceType;
import graal.systems.system.MeasuredScope;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.system.port.RunNamespaceQuotaPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * Le pont de <strong>billing</strong> vers <strong>system</strong> pour mettre l'ALLOUÉ en regard du MESURÉ (ADR 0089,
 * chantiers 4 et 5) : tailles des types d'instance, consommation relevée des runs, espaces et endpoints (ADR 0053),
 * ResourceQuota du namespace des runs.
 *
 * <h2>Pourquoi une classe à part, et des {@link ObjectProvider}</h2>
 * <p>{@code CostManager} est déjà dans un cycle de construction : {@code JobManager} → pont des usages
 * ({@link BillingBridges}) → {@code PaymentMethodManager} → {@code CostManager}. Un pont qui recevrait les ports de
 * {@code system} par son constructeur le refermerait ({@code BeanCurrentlyInCreationException}, mesuré le 2026-10-26).
 * Les ports sont donc résolus à l'APPEL, jamais à la construction.</p>
 *
 * <h2>Sémantique</h2>
 * <ul>
 *   <li><strong>Identité</strong> : celle de l'appel interne ({@link InternalCall}), comme tout pont ; billing a déjà
 *       vérifié le droit de l'appelant ({@code /tenant/admin} pour les coûts, administrateur de la plateforme pour
 *       l'abonnement) ;</li>
 *   <li><strong>Types d'instance</strong> : catalogue GLOBAL ; une mémoire absente compte 0 Gio ;</li>
 *   <li><strong>Quota</strong> : lecture seule, jamais d'erreur pour un refus (la raison est dans le statut).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class BillingMeasureBridges {

    private static final double GIB = 1024d * 1024d * 1024d;

    private final InternalCall internalCall;
    private final ObjectProvider<InstanceTypeManagerInputPort> instanceTypes;
    private final ObjectProvider<MetricManagerInputPort> metrics;
    private final ObjectProvider<RunNamespaceQuotaPort> runQuota;

    public BillingMeasureBridges(InternalCall internalCall,
                                 ObjectProvider<InstanceTypeManagerInputPort> instanceTypes,
                                 ObjectProvider<MetricManagerInputPort> metrics,
                                 ObjectProvider<RunNamespaceQuotaPort> runQuota) {
        this.internalCall = internalCall;
        this.instanceTypes = instanceTypes;
        this.metrics = metrics;
        this.runQuota = runQuota;
    }

    Mono<Map<String, InstanceSize>> instanceSizes(Tenant tenant) {
        return this.internalCall.as(tenant.getId(), Mono.defer(() -> this.instanceTypes.getObject().findInstanceTypes(tenant)
                .filter(type -> type.getId() != null)
                .collectMap(InstanceType::getId, type -> new InstanceSize(type.getCpus(),
                        type.getMemory() == null ? 0d : type.getMemory().toBytes() / GIB))));
    }

    Mono<List<Measured>> measured(Tenant tenant, List<MeasureRequest> requests) {
        List<MeasuredScope> scopes = requests.stream().map(r -> new MeasuredScope(r.kind(), r.id(), r.from(), r.to())).toList();
        return this.internalCall.as(tenant.getId(), Mono.defer(() -> this.metrics.getObject().getConsumption(tenant, scopes))
                .map(list -> list.stream().map(c -> new Measured(c.samples(), c.cpuCoreHours(), c.memoryGibHours())).toList()));
    }

    Mono<RunQuota> runQuota() {
        return Mono.defer(() -> this.runQuota.getObject().read())
                .map(q -> new RunQuota(q.namespace(), q.status(), q.key(), q.hardVcpu(), q.usedVcpu()));
    }

    @Bean
    public ResourceMeasureAdapter billingResourceMeasureBridge() {
        return new ResourceMeasureAdapter() {
            @Override
            public Mono<Map<String, InstanceSize>> instanceSizes(Tenant tenant) {
                return BillingMeasureBridges.this.instanceSizes(tenant);
            }

            @Override
            public Mono<List<Measured>> measured(Tenant tenant, List<MeasureRequest> requests) {
                return BillingMeasureBridges.this.measured(tenant, requests);
            }

            @Override
            public Mono<RunQuota> runQuota() {
                return BillingMeasureBridges.this.runQuota();
            }
        };
    }
}

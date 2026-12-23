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
 * The bridge from <strong>billing</strong> to <strong>system</strong> to set ALLOCATED against MEASURED
 * (ADR 0089, workstreams 4 and 5): sizes of instance types, recorded consumption of runs, workspaces and
 * endpoints (ADR 0053), ResourceQuota of the runs namespace.
 *
 * <h2>Why a separate class, and {@link ObjectProvider}s</h2>
 * <p>{@code CostManager} is already in a construction cycle: {@code JobManager} → usage bridge
 * ({@link BillingBridges}) → {@code PaymentMethodManager} → {@code CostManager}. A bridge that received the
 * {@code system} ports through its constructor would close it ({@code BeanCurrentlyInCreationException},
 * measured on 2026-10-26). The ports are therefore resolved at CALL time, never at construction.</p>
 *
 * <h2>Semantics</h2>
 * <ul>
 *   <li><strong>Identity</strong>: that of the internal call ({@link InternalCall}), like every bridge; billing
 *       has already checked the caller's permission ({@code /tenant/admin} for costs, platform administrator for
 *       the subscription);</li>
 *   <li><strong>Instance types</strong>: GLOBAL catalog; an absent memory counts as 0 GiB;</li>
 *   <li><strong>Quota</strong>: read-only, never an error for a refusal (the reason is in the status).</li>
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

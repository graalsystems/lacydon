package graal.systems.system.domain;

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

import graal.systems.system.InstanceType;
import graal.systems.system.StandardErrorCodes;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.InstanceTypePriceAdapter;
import graal.systems.system.adapter.InstanceTypeRepositoryAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.core.Tenant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.util.Map;


@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class InstanceTypeManager implements InstanceTypeManagerInputPort {

    private static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,99}");

    private final InstanceTypeRepositoryAdapter infrastructureRepositoryAdapter;
    private final RbacService rbacService;
    /** Resolved at call time: the {@code app} bridge to the spending guardrail, without a construction cycle. */
    private final ObjectProvider<InstanceTypePriceAdapter> priceAdapter;

    @Override
    public Flux<InstanceType> findInstanceTypes(Tenant tenant) {
        return this.infrastructureRepositoryAdapter.findInstanceTypes(tenant);
    }

    @Override
    public Mono<InstanceType> findInstanceTypeById(Tenant tenant, String id) {
        return this.infrastructureRepositoryAdapter.findInstanceTypeById(tenant, id);
    }

    @Override
    public Flux<InstanceType> findPricedInstanceTypes(Tenant tenant) {
        return prices(tenant).flatMapMany(prices -> findInstanceTypes(tenant).map(type -> priced(type, prices)));
    }

    @Override
    public Mono<InstanceType> findPricedInstanceTypeById(Tenant tenant, String id) {
        return findInstanceTypeById(tenant, id).flatMap(type -> prices(tenant).map(prices -> priced(type, prices)));
    }

    /**
     * The guardrail's price grid; empty without a bridge or if it cannot be read. The catalog is then returned
     * WITHOUT
     * prices: a missing price tells the agent that the spending cannot be bounded (the guardrail refuses with
     * {@code AGENT_RUN_COST_UNKNOWN}), never that it is zero.
     */
    private Mono<InstanceTypePriceAdapter.Prices> prices(Tenant tenant) {
        InstanceTypePriceAdapter adapter = this.priceAdapter.getIfAvailable();
        InstanceTypePriceAdapter.Prices none = new InstanceTypePriceAdapter.Prices(Map.of(), null);
        if (adapter == null) {
            return Mono.just(none);
        }
        return Mono.defer(() -> adapter.prices(tenant))
                .onErrorResume(e -> {
                    log.warn("Instance types listed without prices: the price grid could not be read ({})", e.toString());
                    return Mono.empty();
                })
                .defaultIfEmpty(none);
    }

    /** Sets the type's price if the grid has one; else leaves price AND currency empty. Visible for tests. */
    static InstanceType priced(InstanceType type, InstanceTypePriceAdapter.Prices prices) {
        BigDecimal price = type.getId() == null || prices.perInstanceMinute() == null ? null : prices.perInstanceMinute().get(type.getId());
        type.setPricePerMinute(price);
        type.setPriceCurrency(price == null ? null : prices.currency());
        return type;
    }

    /**
     * The instance type catalog is GLOBAL: all tenants read it, only the platform
     * administrator writes it (like the runtimes catalog). The permission comes BEFORE any
     * validation of the body (sweep {@code RightBeforeValidationTest}).
     */
    @Override
    public Mono<InstanceType> createInstanceType(Tenant tenant, Mono<InstanceType> body) {
        return platformOnly().then(body.switchIfEmpty(Mono.error(() -> StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))).flatMap(instanceType -> Mono.defer(() -> {
            String refusal = invalid(instanceType);
            if (refusal != null) {
                return Mono.error(StandardErrorCodes.INSTANCE_TYPE_INVALID.wrapAsException(refusal));
            }
            return this.infrastructureRepositoryAdapter.findInstanceTypeById(tenant, instanceType.getId())
                    .flatMap(existing -> Mono.<InstanceType>error(StandardErrorCodes.INSTANCE_TYPE_INVALID
                            .wrapAsException("instance type " + existing.getId() + " already exists")))
                    .switchIfEmpty(Mono.defer(() -> this.infrastructureRepositoryAdapter.createInstanceType(instanceType)));
        }));
    }

    @Override
    public Mono<InstanceType> deleteInstanceTypeById(Tenant tenant, String id) {
        return platformOnly().then(Mono.defer(() -> this.infrastructureRepositoryAdapter.findInstanceTypeById(tenant, id)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.INSTANCE_TYPE_NOT_FOUND.wrapAsException(id)))
                .flatMap(type -> this.infrastructureRepositoryAdapter.isInstanceTypeUsed(id)
                        .flatMap(used -> used
                                ? Mono.<InstanceType>error(StandardErrorCodes.INSTANCE_TYPE_IN_USE.wrapAsException(id))
                                : this.infrastructureRepositoryAdapter.deleteInstanceTypeById(id).thenReturn(type)))));
    }

    private Mono<Void> platformOnly() {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty() : Mono.<Void>error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    /** The reason for refusing an instance type, or {@code null}. Visible for tests. */
    static String invalid(InstanceType type) {
        if (type == null || type.getId() == null || !ID.matcher(type.getId()).matches()) {
            return "id must match " + ID.pattern();
        }
        if (!(type.getCpus() > 0) || type.getCpus() > 512) {
            return "cpus must be in (0, 512]";
        }
        if (type.getMemory() == null || type.getMemory().toMegabytes() < 64) {
            return "memory must be at least 64MB";
        }
        if (type.getStorage() == null || type.getStorage().toMegabytes() < 1) {
            return "storage is mandatory";
        }
        if (type.getGpus() < 0 || type.getGpus() > 16) {
            return "gpus must be in [0, 16]";
        }
        if (type.getGpus() == 0 && type.getGpuMemory() != null) {
            return "gpu_memory without gpus";
        }
        if (type.getFamily() == null || type.getFamily().isBlank() || type.getFamily().length() > 255) {
            return "family is mandatory";
        }
        if (type.getGeneration() < 1) {
            type.setGeneration(1);
        }
        return null;
    }
}

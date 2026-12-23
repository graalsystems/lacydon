package graal.systems.billing.domain;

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

import graal.systems.billing.*;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.CostManagerInputPort;
import graal.systems.billing.port.PriceManagerInputPort;
import graal.systems.core.CostStats;
import graal.systems.core.ProductType;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

import javax.money.Monetary;
import javax.money.MonetaryAmount;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
public class CostManager implements CostManagerInputPort {

    private final PriceManagerInputPort priceManagerInputPort;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final InstantFactory instantFactory;
    private final graal.systems.security.rbac.RbacService rbacService;
    /** ADR 0089 (workstream 4): sizes of the instance types and measured consumption, read in {@code system}. */
    private final graal.systems.billing.adapter.ResourceMeasureAdapter resourceMeasureAdapter;

    @Autowired
    public CostManager(PriceManagerInputPort priceManagerInputPort, UsageRepositoryAdapter usageRepositoryAdapter,
                       InstantFactory instantFactory, graal.systems.security.rbac.RbacService rbacService,
                       graal.systems.billing.adapter.ResourceMeasureAdapter resourceMeasureAdapter) {
        this.priceManagerInputPort = priceManagerInputPort;
        this.usageRepositoryAdapter = usageRepositoryAdapter;
        this.instantFactory = instantFactory;
        this.rbacService = rbacService;
        this.resourceMeasureAdapter = resourceMeasureAdapter;
    }

    /**
     * Costs aggregate usage: same read rule (BillingReads) — the whole tenant for
     * /tenant/admin, a resource for whoever can read it. Internal calls (BillingBridges#findCumulativeCosts)
     * pass, like the platform administrator.
     */
    private Mono<CostStats> costsFor(Tenant tenant, Map<String, String> dimensions, Instant from, Instant to) {
        return this.rbacService.doIfAnyPermissions(tenant, BillingReads.readersOf(tenant, dimensions),
                Mono.defer(() -> Mono.zip(
                        this.usageRepositoryAdapter.getUsageFor(tenant, dimensions, from, to),
                        this.priceManagerInputPort.findPrices(tenant).collectList()
                ).map(computeCostFromUsage())));
    }

    @Override
    public Mono<CostStats> getCostsForTenant(Tenant tenant, Instant from, Instant to) {
        return costsFor(tenant, Map.of(), from, to);
    }

    @Override
    public Mono<Estimation> getEstimation(Tenant tenant, Estimation estimation) {
        // Without a request, the estimate has nothing to compute: explicit 400 (before: IndexOutOfBounds, 500 —
        // sweep of the writes, 2026-10-03).
        if (estimation.getRequests() == null || estimation.getRequests().isEmpty()) {
            return Mono.error(graal.systems.core.SharedErrorCodes.MISSING_PARAMETER.wrapAsException("requests"));
        }
        return this.priceManagerInputPort.findPrices(tenant).collectList()
                .map(prices -> {
                    estimation.setRequests(
                            estimation.getRequests().stream().map(r -> {
                                        UsageForTypeAndReference usageForTypeAndReference = new UsageForTypeAndReference();
                                        usageForTypeAndReference.setUsage(List.of(r.getQuantity()));
                                        usageForTypeAndReference.setPeriod(List.of(this.instantFactory.now()));
                                        usageForTypeAndReference.setProductReference(r.getProductReference());
                                        usageForTypeAndReference.setProductType(r.getProductType());
                                        return Tuples.of(r, usageForTypeAndReference);
                                    })
                                    .map(t2 -> {
                                        UsageForTypeAndReference usageForTypeAndReference = t2.getT2();
                                        CostStats costStats = computeCostFromUsage().apply(Tuples.of(List.of(usageForTypeAndReference), prices));
                                        Request request = t2.getT1();
                                        request.setCurrency(costStats.getTotal().getCurrency().getCurrencyCode());
                                        request.setAmount(costStats.getTotal().getNumber().numberValueExact(BigDecimal.class));
                                        return request;
                                    }).collect(Collectors.toList()));

                    BigDecimal total = estimation.getRequests().stream().map(r -> r.getAmount()).reduce(BigDecimal.ZERO, BigDecimal::add);
                    estimation.setAmount(total);
                    estimation.setCurrency(estimation.getRequests().get(0).getCurrency()); // TODO Manage currencies...
                    return estimation;
                });
    }

    private Function<Tuple2<List<UsageForTypeAndReference>, List<Price>>, CostStats> computeCostFromUsage() {
        return zip -> {
            List<UsageForTypeAndReference> usages = zip.getT1();
            Map<Tuple2<ProductType, String>, Price> prices = zip.getT2().stream().collect(Collectors.toMap(p -> Tuples.of(p.getProductType(), p.getProductReference()), p -> p));

            MonetaryAmount total = Monetary.getDefaultAmountFactory()
                    .setCurrency(Constants.DEFAULT_CURRENCY)
                    .setNumber(BigDecimal.ZERO)
                    .setContext(Constants.DEFAULT_MONETARY_CONTEXT)
                    .create();

            SortedMap<Instant, MonetaryAmount> period = new TreeMap<>();
            Map<String, BigDecimal> byType = new java.util.TreeMap<>();

            for (UsageForTypeAndReference usage : usages) {

                Price price = prices.get(Tuples.of(usage.getProductType(), usage.getProductReference()));
                if (price != null) {

                    MonetaryAmount baseAmount = switch (price.getProductType()) {
                        case INSTANCE ->
                            // Price for instance are stored in month, and billed by minute
                                price.getAmount().divide(BigDecimal.valueOf(Constants.MINUTES_IN_MONTH));
                        // Egress traffic and logs: per GB
                        case EGRESS, LOGS -> price.getAmount();
                        // 2026-10-26: like InvoiceManager.items — support is billed at its unit price.
                        // Before: `default -> IllegalStateException`, and GET /costs returned 500 as soon as a priced
                        // SUPPORT usage existed in the window (the invoice, for its part, counted it).
                        case SUPPORT -> price.getAmount();
                    };

                    for (int i = 0; i < usage.getPeriod().size(); i++) {
                        MonetaryAmount usageOnPeriod = baseAmount.multiply(usage.getUsage().get(i));
                        total = total.add(usageOnPeriod);
                        period.merge(usage.getPeriod().get(i), usageOnPeriod, MonetaryAmount::add);
                        byType.merge(price.getProductType().name(), usageOnPeriod.getNumber().numberValueExact(BigDecimal.class), BigDecimal::add);
                    }
                } else {
                    log.error("Price not found for {}/{}", usage.getProductType(), usage.getProductReference());
                }
            }

            CostStats stats = new CostStats();
            stats.setTotal(total);
            stats.setPeriod(period.keySet().stream().toList());
            stats.setBudget(period.values().stream().map(v -> v.getNumber().numberValueExact(BigDecimal.class)).toList());

            // Compute cumulative
            List<BigDecimal> cumulative = period
                    .values()
                    .stream()
                    .map(v -> v.getNumber().numberValueExact(BigDecimal.class))
                    .collect(ArrayList::new, (sums, number) -> {
                        if (sums.isEmpty()) {
                            sums.add(number);
                        } else {
                            sums.add(sums.get(sums.size() - 1).add(number));
                        }
                    }, (sums1, sums2) -> {
                        if (!sums1.isEmpty()) {
                            BigDecimal sum = sums1.get(sums1.size() - 1);
                            sums2.replaceAll(num -> sum.add(num));
                        }
                        sums1.addAll(sums2);
                    });
            stats.setCumulative(cumulative);
            // F8.12 (2026-10-10): the total per product type (INSTANCE, EGRESS, LOGS) — this was a TODO.
            stats.setByType(byType);

            // Compute projection
//            SortedMap<Instant, BigDecimal> estimate = new TreeMap<>();
//            SimpleRegression regression = new SimpleRegression();
//            period.forEach((k, v) -> regression.addData(k.getEpochSecond(), v.doubleValue()));
//
//            Instant lastPeriod = period.lastKey();
//
//            double duration = Duration.between(lastPeriod, this.instantFactory.now()).getSeconds();
//
//            int numberOfPoints = 10;
//            for (int i = 0; i < numberOfPoints; i++) {
//                double amountToAdd = duration * (1 + (i + 1) / numberOfPoints);
//                Instant newPoint = lastPeriod.plus((long) amountToAdd, ChronoUnit.SECONDS);
//                BigDecimal newValue = BigDecimal.valueOf(regression.predict(newPoint.getEpochSecond()));
//                estimate.put(newPoint, newValue);
//            }
//            stats.setBudgetUpperProjection(estimate.values().stream().toList());
//            stats.setProjectionPeriod(estimate.keySet().stream().toList());

            return stats;
        };
    }

    /**
     * F8.12 (2026-10-10): the cost of EACH of the tenant's projects over the window, from most to least
     * expensive, plus a line without a project if there is unattached usage. View of the whole tenant:
     * {@code /tenant/admin} (like {@code GET /costs} without a dimension).
     *
     * <p>ADR 0089, workstream 4: each line also carries its utilization rate ({@link ResourceUtilization}). It never
     * makes the costs fail: an unavailable measurement (readings turned off, unreadable catalog) leaves the fields
     * absent, logged at WARN.</p>
     */
    @Override
    public Flux<graal.systems.billing.ProjectCost> getCostsByProject(Tenant tenant, Instant from, Instant to) {
        return BillingReads.asTenantAdministrator(this.rbacService, tenant, Flux.defer(() -> Mono.zip(
                        this.usageRepositoryAdapter.getUsageByProject(tenant, from, to),
                        this.priceManagerInputPort.findPrices(tenant).collectList(),
                        utilizationByProject(tenant, from, to))
                .flatMapIterable(zip -> {
                    java.util.Set<Tuple2<graal.systems.core.ProductType, String>> priced = zip.getT2().stream()
                            .map(p -> Tuples.of(p.getProductType(), p.getProductReference()))
                            .collect(Collectors.toSet());
                    Map<String, ResourceUtilization.Utilization> utilization = zip.getT3();
                    List<graal.systems.billing.ProjectCost> costs = new ArrayList<>();
                    zip.getT1().forEach((project, usages) -> {
                        CostStats stats = computeCostFromUsage().apply(Tuples.of(usages, zip.getT2()));
                        List<String> unpriced = usages.stream()
                                .filter(u -> !priced.contains(Tuples.of(u.getProductType(), u.getProductReference())))
                                .map(u -> u.getProductType() + "/" + u.getProductReference())
                                .sorted().distinct().toList();
                        ResourceUtilization.Utilization u = utilization.get(project);
                        costs.add(new graal.systems.billing.ProjectCost(project,
                                stats.getTotal().getNumber().numberValueExact(BigDecimal.class),
                                stats.getTotal().getCurrency().getCurrencyCode(),
                                stats.getByType(), unpriced,
                                u == null ? null : u.cpuAllocatedCoreHours(),
                                u == null ? null : u.cpuUsedCoreHours(),
                                u == null ? null : u.cpuUtilization(),
                                u == null ? null : u.memoryAllocatedGbHours(),
                                u == null ? null : u.memoryUsedGbHours(),
                                u == null ? null : u.memoryUtilization(),
                                u == null ? null : u.coverage()));
                    });
                    costs.sort(java.util.Comparator.comparing(graal.systems.billing.ProjectCost::amount).reversed());
                    return costs;
                })));
    }

    /** The utilization rate of each project ({@code null} = no project); empty if the measurement is unavailable. */
    private Mono<Map<String, ResourceUtilization.Utilization>> utilizationByProject(Tenant tenant, Instant from, Instant to) {
        return this.usageRepositoryAdapter.findInstanceUsageLines(tenant.getId(), from, to).collectList()
                .flatMap(lines -> lines.isEmpty() ? Mono.just(new HashMap<String, ResourceUtilization.Utilization>())
                        : this.resourceMeasureAdapter.instanceSizes(tenant).flatMap(sizes -> {
                            ResourceUtilization.Plan plan = ResourceUtilization.plan(lines, sizes);
                            List<graal.systems.billing.MeasureRequest> requests = plan.requests();
                            Mono<List<graal.systems.billing.Measured>> measured = requests.isEmpty()
                                    ? Mono.just(List.of()) : this.resourceMeasureAdapter.measured(tenant, requests);
                            return measured.map(plan::result);
                        }))
                .onErrorResume(e -> {
                    log.warn("Utilization rate unavailable for {}: {}", tenant.getId(), e.toString());
                    // HashMap, not Map.of(): the key of the "no project" entry is null.
                    return Mono.just(new HashMap<>());
                });
    }

    @Override
    public Mono<CostStats> getCostsForJob(Tenant tenant, String job, Instant from, Instant to) {
        return costsFor(tenant, Map.of("job_id", job), from, to);
    }

    @Override
    public Mono<CostStats> getCostsForJobRun(Tenant tenant, String job, String jobRun, Instant from, Instant to) {
        return costsFor(tenant, Map.of("job_id", job, "run_id", jobRun), from, to);
    }

    @Override
    public Mono<CostStats> getCostsForProject(Tenant tenant, String project, Instant from, Instant to) {
        return costsFor(tenant, Map.of("project_id", project), from, to);
    }

    @Override
    public Mono<CostStats> getCostsForWorkflow(Tenant tenant, String workflow, Instant from, Instant to) {
        return costsFor(tenant, Map.of("workflow_id", workflow), from, to);
    }

    @Override
    public Mono<CostStats> getCostsForWorkflowRun(Tenant tenant, String workflow, String workflowRun, Instant from, Instant to) {
        // 2026-10-26: the usage of a step run carries workflow_run_id (EventManager/RunUsage); its `run_id` is
        // that of the step's JOB run — filtering on run_id = the workflow run never found anything.
        return costsFor(tenant, Map.of("workflow_id", workflow, "workflow_run_id", workflowRun), from, to);
    }
}

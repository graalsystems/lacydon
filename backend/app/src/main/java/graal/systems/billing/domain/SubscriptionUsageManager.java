package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BillingMode;
import graal.systems.billing.InstanceSize;
import graal.systems.billing.InstanceUsageLine;
import graal.systems.billing.RunQuota;
import graal.systems.billing.StandardErrorCodes;
import graal.systems.billing.SubscriptionUsage;
import graal.systems.billing.adapter.ResourceMeasureAdapter;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.billing.port.SubscriptionUsageManagerInputPort;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The "Subscription" page (ADR 0089, decision 4, workstream 5): in {@code self-hosted}, the customer pays the
 * vendor a
 * subscription per vCPU of the execution quota. The page sets side by side the SUBSCRIBED vCPUs (setting
 * {@code graal.billing.subscription.vcpu}), the CPU QUOTA of the runs namespace (ResourceQuota, read-only) and
 * the PEAK
 * actually allocated over the period ({@link VcpuPeak}, from the {@code INSTANCE} usage of all tenants).
 *
 * <ul>
 *   <li>{@code saas}: 501 {@code feature_disabled} ({@value #FEATURE}) — the per-vCPU subscription only concerns
 *       the installation at a customer's site;</li>
 *   <li>PLATFORM administrator only (the quota and the peak cover the whole installation): 403 otherwise;</li>
 *   <li>an unreadable quota (403 on {@code resourcequotas}, no quota, no cluster) returns a null {@code
 *   vcpu_quota} and
 *       the reason, never an error; graal adds no Role (rule 4 of {@code CLAUDE.md});</li>
 *   <li>if the period contains the present instant, the peak also takes into account what the quota counts as
 *   allocated
 *       now ({@code status.used}): running workloads do not have a usage line yet;</li>
 *   <li>the same peak is returned for each UTC calendar month of the period, for the monthly statement.</li>
 * </ul>
 */
@Slf4j
@Service
public class SubscriptionUsageManager implements SubscriptionUsageManagerInputPort {

    /** The feature turned off in {@code saas}, returned in the {@code reason} of the 501. */
    public static final String FEATURE = "billing.vcpu-subscription";
    /** The property for subscribed vCPUs. */
    public static final String SUBSCRIBED_PROPERTY = "graal.billing.subscription.vcpu";

    /** A period that ends within this margin of now contains the present instant. */
    static final Duration NOW_SLACK = Duration.ofMinutes(5);
    /** The most months returned: three years. */
    static final int MAX_MONTHS = 36;

    private final BillingMode mode;
    private final RbacService rbacService;
    private final UsageRepositoryAdapter usageRepositoryAdapter;
    private final ResourceMeasureAdapter resourceMeasureAdapter;
    private final InstantFactory instantFactory;
    private final BigDecimal subscribed;

    @Autowired
    public SubscriptionUsageManager(BillingMode mode, RbacService rbacService, UsageRepositoryAdapter usageRepositoryAdapter,
                                    ResourceMeasureAdapter resourceMeasureAdapter, InstantFactory instantFactory,
                                    @Value("${" + SUBSCRIBED_PROPERTY + ":}") String subscribed) {
        this.mode = mode;
        this.rbacService = rbacService;
        this.usageRepositoryAdapter = usageRepositoryAdapter;
        this.resourceMeasureAdapter = resourceMeasureAdapter;
        this.instantFactory = instantFactory;
        this.subscribed = parseSubscribed(subscribed);
    }

    /**
     * Empty or absent: unknown ({@code null}). Otherwise a strictly positive number of vCPUs; any other value stops
     * startup, naming the variable — like {@link BillingMode#parse}.
     */
    static BigDecimal parseSubscribed(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            BigDecimal value = new BigDecimal(raw.trim());
            if (value.signum() > 0) {
                return value;
            }
        } catch (NumberFormatException e) {
            // handled below
        }
        throw new IllegalArgumentException(SUBSCRIBED_PROPERTY + " (GRAAL_BILLING_SUBSCRIPTION_VCPU) is '" + raw.trim()
                + "': expected the number of subscribed vCPUs (strictly positive, ADR 0089), or empty if unknown");
    }

    @Override
    public Mono<SubscriptionUsage> getSubscriptionUsage(Tenant tenant, Instant from, Instant to) {
        if (this.mode.isSaas()) {
            return Mono.error(new FeatureDisabledException(FEATURE));
        }
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? compute(tenant, from, to)
                        : Mono.error(StandardErrorCodes.UNAUTHORIZED.wrapAsException()));
    }

    private Mono<SubscriptionUsage> compute(Tenant tenant, Instant from, Instant to) {
        Mono<RunQuota> quota = this.resourceMeasureAdapter.runQuota()
                .onErrorResume(e -> {
                    log.warn("Subscription: runs namespace quota unavailable: {}", e.toString());
                    return Mono.just(RunQuota.unavailable());
                })
                .defaultIfEmpty(RunQuota.unavailable());
        Instant now = this.instantFactory.now();
        Mono<Peaks> peaks = this.usageRepositoryAdapter.findInstanceUsageLines(null, from, null).collectList()
                .flatMap(lines -> lines.isEmpty() ? Mono.just(Peaks.of(lines, Map.of(), from, to, now))
                        : this.resourceMeasureAdapter.instanceSizes(tenant)
                        .map(sizes -> Peaks.of(lines, sizes, from, to, now)));
        return Mono.zip(quota, peaks).map(zip -> {
            RunQuota q = zip.getT1();
            Peaks p = zip.getT2();
            VcpuPeak.Result period = to.isBefore(now.minus(NOW_SLACK)) ? p.period() : withRunning(p.period(), q, now);
            return new SubscriptionUsage(this.mode.value(), new SubscriptionUsage.Period(from, to), this.subscribed,
                    vcpu(q.hardVcpu()), q.status(), q.key(), q.namespace(), vcpu(q.usedVcpu()), vcpu(period.vcpus()),
                    period.at(), period.unsizedInstanceTypes(),
                    p.months().stream().map(month -> month(month, from, to, now, q)).toList());
        });
    }

    /** The peak of the whole period and of each of its months, from the same usage lines. */
    private record Peaks(VcpuPeak.Result period, List<MonthPeak> months) {

        static Peaks of(List<InstanceUsageLine> lines, Map<String, InstanceSize> sizes, Instant from, Instant to, Instant now) {
            return new Peaks(VcpuPeak.compute(lines, sizes, from, to), monthsOf(from, to, now).stream()
                    .map(month -> new MonthPeak(month, VcpuPeak.compute(lines, sizes,
                            latest(from, startOf(month)), earliest(to, startOf(month.plusMonths(1))))))
                    .toList());
        }
    }

    private record MonthPeak(YearMonth month, VcpuPeak.Result peak) {
    }

    /**
     * The UTC calendar months that {@code [from, to)} touches, the oldest first, none after the current one: the
     * last {@value #MAX_MONTHS} at most.
     */
    static List<YearMonth> monthsOf(Instant from, Instant to, Instant now) {
        Instant end = earliest(to, now);
        if (!end.isAfter(from)) {
            return List.of();
        }
        YearMonth last = YearMonth.from(end.minusNanos(1).atZone(ZoneOffset.UTC));
        YearMonth first = YearMonth.from(from.atZone(ZoneOffset.UTC));
        YearMonth oldest = last.minusMonths(MAX_MONTHS - 1L);
        List<YearMonth> months = new ArrayList<>();
        for (YearMonth month = first.isBefore(oldest) ? oldest : first; !month.isAfter(last); month = month.plusMonths(1)) {
            months.add(month);
        }
        return months;
    }

    private static SubscriptionUsage.Month month(MonthPeak m, Instant from, Instant to, Instant now, RunQuota quota) {
        Instant start = startOf(m.month());
        Instant end = startOf(m.month().plusMonths(1));
        boolean complete = !from.isAfter(start) && !to.isBefore(end) && !now.isBefore(end);
        boolean current = end.isAfter(now) && !to.isBefore(now.minus(NOW_SLACK));
        VcpuPeak.Result peak = current ? withRunning(m.peak(), quota, now) : m.peak();
        return new SubscriptionUsage.Month(m.month().toString(), complete, vcpu(peak.vcpus()), peak.at(),
                peak.unsizedInstanceTypes());
    }

    /** What the quota counts as allocated now, when it is above the peak: running workloads have no usage line yet. */
    private static VcpuPeak.Result withRunning(VcpuPeak.Result peak, RunQuota quota, Instant now) {
        Double used = quota.usedVcpu();
        return used != null && (peak.vcpus() == null || used > peak.vcpus())
                ? new VcpuPeak.Result(used, now, peak.unsizedInstanceTypes()) : peak;
    }

    private static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    private static Instant latest(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant earliest(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    static BigDecimal vcpu(Double value) {
        return value == null ? null : BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP);
    }
}

package graal.systems.billing.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.billing.BillingMode;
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

/**
 * La page « Abonnement » (ADR 0089, décision 4, chantier 5) : en {@code self-hosted}, le client paie à l'éditeur un
 * abonnement au vCPU du quota d'exécution. La page met côte à côte les vCPU SOUSCRITS (réglage
 * {@code graal.billing.subscription.vcpu}), le QUOTA CPU du namespace des runs (ResourceQuota, lecture seule) et le PIC
 * réellement alloué sur la période ({@link VcpuPeak}, depuis les usages {@code INSTANCE} de tous les locataires).
 *
 * <ul>
 *   <li>{@code saas} : 501 {@code feature_disabled} ({@value #FEATURE}) — l'abonnement au vCPU ne concerne que
 *       l'installation chez le client ;</li>
 *   <li>administrateur de la PLATEFORME seul (le quota et le pic portent sur toute l'installation) : 403 sinon ;</li>
 *   <li>un quota illisible (403 sur {@code resourcequotas}, pas de quota, pas de cluster) rend {@code vcpu_quota} nul et
 *       la raison, jamais une erreur ; graal n'ajoute aucun Role (règle 4 du {@code CLAUDE.md}) ;</li>
 *   <li>si la période contient l'instant présent, le pic tient aussi compte de ce que le quota compte comme alloué
 *       maintenant ({@code status.used}) : les charges en cours n'ont pas encore de ligne d'usage.</li>
 * </ul>
 */
@Slf4j
@Service
public class SubscriptionUsageManager implements SubscriptionUsageManagerInputPort {

    /** La fonction coupée en {@code saas}, rendue dans {@code reason} du 501. */
    public static final String FEATURE = "billing.vcpu-subscription";
    /** La propriété des vCPU souscrits. */
    public static final String SUBSCRIBED_PROPERTY = "graal.billing.subscription.vcpu";

    /** Une période qui finit à moins de cette marge de maintenant contient l'instant présent. */
    static final Duration NOW_SLACK = Duration.ofMinutes(5);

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
     * Vide ou absent : inconnu ({@code null}). Sinon un nombre de vCPU strictement positif ; toute autre valeur arrête le
     * démarrage en nommant la variable — comme {@link BillingMode#parse}.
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
            // traité ci-dessous
        }
        throw new IllegalArgumentException(SUBSCRIBED_PROPERTY + " (GRAAL_BILLING_SUBSCRIPTION_VCPU) = « " + raw.trim()
                + " » : nombre de vCPU souscrits attendu (strictement positif, ADR 0089), ou vide si inconnu");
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
                    log.warn("Abonnement : quota du namespace des runs indisponible : {}", e.toString());
                    return Mono.just(RunQuota.unavailable());
                })
                .defaultIfEmpty(RunQuota.unavailable());
        Mono<VcpuPeak.Result> peak = this.usageRepositoryAdapter.findInstanceUsageLines(null, from, null).collectList()
                .flatMap(lines -> lines.isEmpty() ? Mono.just(new VcpuPeak.Result(0d, null, java.util.List.of()))
                        : this.resourceMeasureAdapter.instanceSizes(tenant)
                        .map(sizes -> VcpuPeak.compute(lines, sizes, from, to)));
        Instant now = this.instantFactory.now();
        return Mono.zip(quota, peak).map(zip -> {
            RunQuota q = zip.getT1();
            VcpuPeak.Result p = zip.getT2();
            Double peakVcpus = p.vcpus();
            Instant peakAt = p.at();
            boolean includesNow = !to.isBefore(now.minus(NOW_SLACK));
            if (includesNow && q.usedVcpu() != null && (peakVcpus == null || q.usedVcpu() > peakVcpus)) {
                peakVcpus = q.usedVcpu();
                peakAt = now;
            }
            return new SubscriptionUsage(this.mode.value(), new SubscriptionUsage.Period(from, to), this.subscribed,
                    vcpu(q.hardVcpu()), q.status(), q.key(), q.namespace(), vcpu(q.usedVcpu()), vcpu(peakVcpus), peakAt,
                    p.unsizedInstanceTypes());
        });
    }

    static BigDecimal vcpu(Double value) {
        return value == null ? null : BigDecimal.valueOf(value).setScale(3, RoundingMode.HALF_UP);
    }
}

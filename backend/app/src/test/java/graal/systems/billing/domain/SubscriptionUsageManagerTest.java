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
import graal.systems.billing.SubscriptionUsage;
import graal.systems.billing.adapter.ResourceMeasureAdapter;
import graal.systems.billing.adapter.UsageRepositoryAdapter;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;

/** ADR 0089, workstream 5: the "Subscription" page ({@link SubscriptionUsageManager}). */
class SubscriptionUsageManagerTest {

    static final Instant NOW = Instant.parse("2026-10-26T12:00:00Z");
    static final Instant FROM = Instant.parse("2026-10-01T00:00:00Z");

    RbacService rbac;
    UsageRepositoryAdapter usages;
    ResourceMeasureAdapter measures;
    Tenant tenant;

    @BeforeEach
    void setUp() {
        this.rbac = Mockito.mock(RbacService.class);
        this.usages = Mockito.mock(UsageRepositoryAdapter.class);
        this.measures = Mockito.mock(ResourceMeasureAdapter.class);
        this.tenant = new Tenant();
        this.tenant.setId("graal-admin");
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        Mockito.when(this.measures.instanceSizes(any())).thenReturn(Mono.just(Map.of("m.large", new InstanceSize(4, 16))));
        Mockito.when(this.usages.findInstanceUsageLines(isNull(), any(), isNull())).thenReturn(Flux.just(
                new InstanceUsageLine("a", "p", "r", null, null, "m.large", 120, 2, Instant.parse("2026-10-10T12:00:00Z"))));
    }

    SubscriptionUsageManager manager(BillingMode mode, String subscribed) {
        return new SubscriptionUsageManager(mode, this.rbac, this.usages, this.measures, () -> NOW, subscribed);
    }

    @Test
    @DisplayName("saas: 501 feature_disabled billing.vcpu-subscription, without reading anything")
    void saasIsDisabled() {
        assertThatThrownBy(() -> manager(BillingMode.SAAS, "64").getSubscriptionUsage(this.tenant, FROM, NOW).block())
                .isInstanceOf(FeatureDisabledException.class).hasMessageContaining(SubscriptionUsageManager.FEATURE);
        Mockito.verifyNoInteractions(this.usages, this.measures);
    }

    @Test
    @DisplayName("reserved to the platform administrator: 403 UNAUTHORIZED otherwise")
    void platformAdministratorOnly() {
        Mockito.when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        assertThatThrownBy(() -> manager(BillingMode.SELF_HOSTED, "64").getSubscriptionUsage(this.tenant, FROM, NOW).block())
                .isInstanceOf(InternalException.class).hasMessageContaining("UNAUTHORIZED");
        Mockito.verifyNoInteractions(this.usages, this.measures);
    }

    @Test
    @DisplayName("subscribed, quota and peak; the peak takes into account what is allocated NOW when the period contains it")
    void subscribedQuotaPeak() {
        Mockito.when(this.measures.runQuota()).thenReturn(Mono.just(new RunQuota("graal-run", "ok", "limits.cpu", 48d, 6d)));
        SubscriptionUsage usage = manager(BillingMode.SELF_HOSTED, "64").getSubscriptionUsage(this.tenant, FROM, NOW).block();
        assertThat(usage.mode()).isEqualTo("self-hosted");
        assertThat(usage.vcpuSubscribed()).isEqualByComparingTo("64");
        assertThat(usage.vcpuQuota()).isEqualByComparingTo("48");
        assertThat(usage.vcpuQuotaStatus()).isEqualTo("ok");
        assertThat(usage.vcpuInUse()).isEqualByComparingTo("6");
        assertThat(usage.vcpuPeakAllocated()).as("2 × m.large = 8 vCPU > 6 running").isEqualByComparingTo("8");
        assertThat(usage.vcpuPeakAt()).as("120 minutes d'instance sur 2 instances = 1 h").isEqualTo(Instant.parse("2026-10-10T11:00:00Z"));

        Mockito.when(this.measures.runQuota()).thenReturn(Mono.just(new RunQuota("graal-run", "ok", "limits.cpu", 48d, 12d)));
        SubscriptionUsage busy = manager(BillingMode.SELF_HOSTED, "64").getSubscriptionUsage(this.tenant, FROM, NOW).block();
        assertThat(busy.vcpuPeakAllocated()).as("running loads do not have a usage line yet").isEqualByComparingTo("12");
        assertThat(busy.vcpuPeakAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("unknowns returned null with their reason: setting absent, quota forbidden (403), reader down")
    void unknownsAreNull() {
        Mockito.when(this.measures.runQuota()).thenReturn(Mono.just(new RunQuota("graal-run", "forbidden", null, null, null)));
        SubscriptionUsage usage = manager(BillingMode.SELF_HOSTED, "").getSubscriptionUsage(this.tenant, FROM, NOW).block();
        assertThat(usage.vcpuSubscribed()).isNull();
        assertThat(usage.vcpuQuota()).isNull();
        assertThat(usage.vcpuQuotaStatus()).isEqualTo("forbidden");
        assertThat(usage.vcpuPeakAllocated()).isEqualByComparingTo("8");

        Mockito.when(this.measures.runQuota()).thenReturn(Mono.error(new FeatureDisabledException("kubernetes-scheduler")));
        assertThat(manager(BillingMode.SELF_HOSTED, null).getSubscriptionUsage(this.tenant, FROM, NOW).block().vcpuQuotaStatus())
                .isEqualTo(RunQuota.UNAVAILABLE);
    }

    @Test
    @DisplayName("GRAAL_BILLING_SUBSCRIPTION_VCPU: empty = unknown; a number > 0; otherwise startup stops, naming the variable")
    void subscribedIsParsed() {
        assertThat(SubscriptionUsageManager.parseSubscribed(" ")).isNull();
        assertThat(SubscriptionUsageManager.parseSubscribed("32")).isEqualByComparingTo("32");
        assertThat(SubscriptionUsageManager.parseSubscribed("12.5")).isEqualByComparingTo("12.5");
        assertThatThrownBy(() -> SubscriptionUsageManager.parseSubscribed("0")).hasMessageContaining("GRAAL_BILLING_SUBSCRIPTION_VCPU");
        assertThatThrownBy(() -> SubscriptionUsageManager.parseSubscribed("many")).hasMessageContaining("GRAAL_BILLING_SUBSCRIPTION_VCPU");
    }
}

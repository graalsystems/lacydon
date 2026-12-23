package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Quotas;
import graal.systems.system.Quota;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** D6 (2026-10-27): the default cap on the sum of a tenant's runs, set by the chart. */
class RunQuotaDefaultsTest {

    @Test
    @DisplayName("the application defaults: 8 vCPU and 16 GiB")
    void defaults() {
        assertThat(new RunQuotaDefaults("8", "16").limits())
                .containsEntry(Quotas.RUNS_CPU_MAX, 8).containsEntry(Quotas.RUNS_MEMORY_MAX, 16)
                .containsEntry(Quotas.YARN_CONTAINERS_MAX, 8).containsEntry(Quotas.YARN_CONTAINER_MEMORY_MAX, 4096)
                .containsEntry(Quotas.YARN_CONTAINER_VCORES_MAX, 2).hasSize(5);
    }

    @Test
    @DisplayName("ADR 0105, H7: the caps of the YARN bridge stand in for the default row of the yarn.* keys; invalid, startup stops")
    void yarnBridgeLimitsAreTheYarnDefaults() {
        RunQuotaDefaults defaults = new RunQuotaDefaults("8", "16", "32", "8192", "4");
        assertThat(defaults.synthesize(Quotas.YARN_CONTAINERS_MAX))
                .extracting(Quota::getKey, Quota::getScope, Quota::getLimit, Quota::getName)
                .containsExactly(Quotas.YARN_CONTAINERS_MAX, "default", 32, "Max YARN containers per request");
        assertThat(defaults.apply(quota(Quotas.YARN_CONTAINER_MEMORY_MAX, "tenant", 2048)).getLimit()).isEqualTo(2048);
        assertThatThrownBy(() -> new RunQuotaDefaults("8", "16", "0", "4096", "2"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_YARN_MAX_CONTAINERS");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "0", "-4", "8.5", "huit"})
    @DisplayName("empty, zero, negative, decimal or text: startup stops, naming the variable")
    void anInvalidValueStopsTheStart(String raw) {
        assertThatThrownBy(() -> new RunQuotaDefaults(raw, "16"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_QUOTA_RUNS_CPU_MAX");
        assertThatThrownBy(() -> new RunQuotaDefaults("8", raw))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("GRAAL_QUOTA_RUNS_MEMORY_MAX");
    }

    @Test
    @DisplayName("only a default-scope row of a configured key takes the setting; tenant and sku stay")
    void onlyTheDefaultRowFollowsTheSetting() {
        RunQuotaDefaults defaults = new RunQuotaDefaults("12", "24");
        assertThat(defaults.apply(quota(Quotas.RUNS_CPU_MAX, "default", 4)).getLimit()).isEqualTo(12);
        assertThat(defaults.apply(quota(Quotas.RUNS_CPU_MAX, "tenant", 4)).getLimit()).isEqualTo(4);
        assertThat(defaults.apply(quota(Quotas.RUNS_MEMORY_MAX, "sku", 32)).getLimit()).isEqualTo(32);
        assertThat(defaults.apply(quota(Quotas.JOB_CPU_MAX, "default", 4)).getLimit()).isEqualTo(4);
        assertThat(defaults.synthesize(Quotas.RUNS_MEMORY_MAX))
                .extracting(Quota::getKey, Quota::getScope, Quota::getLimit)
                .containsExactly(Quotas.RUNS_MEMORY_MAX, "default", 24);
    }

    private static Quota quota(String key, String scope, int limit) {
        Quota quota = new Quota();
        quota.setKey(key);
        quota.setScope(scope);
        quota.setLimit(limit);
        return quota;
    }
}

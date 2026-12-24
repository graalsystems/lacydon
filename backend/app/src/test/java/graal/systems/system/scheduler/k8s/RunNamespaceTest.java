package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.k8s.NamespaceUtils;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The run namespace is <strong>received</strong>, never created.
 *
 * <p>{@code getOrCreateNamespace} computed {@code "tenant-" + tenant.getId()} and <strong>created the
 * Namespace</strong>. On the paved road, all three gestures are impossible: {@code Namespace} is
 * cluster-scoped, the scheduler's permissions are bounded to {@code graal-run} only, and this namespace
 * must receive no Secret. First execution of a job: guaranteed 403.</p>
 */
class RunNamespaceTest {

    private NamespaceUtils namespaceUtils;
    private Tenant tenant;

    @BeforeEach
    void before() {
        this.namespaceUtils = new NamespaceUtils();
        this.tenant = new Tenant();
        this.tenant.setId("energie-demo");
    }

    @Test
    @DisplayName("the configured namespace is used as is, for all tenants")
    void theConfiguredNamespaceWins() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant)).isEqualTo("graal-run");

        Tenant another = new Tenant();
        another.setId("another");
        assertThat(this.namespaceUtils.getRunNamespace(another)).isEqualTo("graal-run");
    }

    @Test
    @DisplayName("without configuration, fallback to the legacy name — but still without creating it")
    void withoutConfigurationTheLegacyNameIsUsedButNeverCreated() {
        this.namespaceUtils.setRunNamespace("");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant)).isEqualTo("tenant-energie-demo");
    }

    @Test
    @DisplayName("the event watcher recognizes the configured execution namespace")
    void theEventWatcherRecognisesTheConfiguredNamespace() {
        this.namespaceUtils.setRunNamespace("graal-run");

        // The historical filter was `startsWith("tenant-")`. With a single, configured namespace,
        // it is false for ALL events: the watcher would ignore everything, and no run would
        // ever change state.
        assertThat(this.namespaceUtils.isRunNamespace("graal-run")).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("tenant-energie-demo")).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace("graal")).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace(null)).isFalse();
    }

    @Test
    @DisplayName("without configuration, the watcher keeps the legacy convention")
    void withoutConfigurationTheWatcherKeepsTheLegacyConvention() {
        this.namespaceUtils.setRunNamespace(null);

        assertThat(this.namespaceUtils.isRunNamespace("tenant-energie-demo")).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("graal-run")).isFalse();
    }

    // --- 2026-10-23: the target's namespace ----------------------------------------------------

    private static KubernetesTarget target(String namespace) {
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        return target;
    }

    @Test
    @DisplayName("a target that names its namespace takes precedence over graal.run.namespace; empty or absent: the configured one")
    void theTargetNamespaceWinsWhenSet() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target("team-data"))).isEqualTo("team-data");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target(" team-data "))).isEqualTo("team-data");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target(null))).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, target("  "))).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(this.tenant, null)).isEqualTo("graal-run");
        assertThat(this.namespaceUtils.getRunNamespace(null, target("team-data"))).isEqualTo("team-data");
    }

    @Test
    @DisplayName("the watcher of a namespaced target accepts only THAT namespace, not graal-run")
    void theWatcherOfATargetAcceptsOnlyItsNamespace() {
        this.namespaceUtils.setRunNamespace("graal-run");

        assertThat(this.namespaceUtils.isRunNamespace("team-data", target("team-data"))).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("graal-run", target("team-data"))).isFalse();
        assertThat(this.namespaceUtils.isRunNamespace(null, target("team-data"))).isFalse();
        // Without its own namespace: the previous rule.
        assertThat(this.namespaceUtils.isRunNamespace("graal-run", target(null))).isTrue();
        assertThat(this.namespaceUtils.isRunNamespace("team-data", target(null))).isFalse();
    }

    @Test
    @DisplayName("a namespace is a DNS-1123 label of at most 63 characters")
    void aNamespaceIsADns1123Label() {
        assertThat(NamespaceUtils.isValidNamespace("graal-run")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("a")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("0team-2")).isTrue();
        assertThat(NamespaceUtils.isValidNamespace("a".repeat(63))).isTrue();

        assertThat(NamespaceUtils.isValidNamespace("a".repeat(64))).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("Graal-Run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("-graal")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal-")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal.run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("graal_run")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace("")).isFalse();
        assertThat(NamespaceUtils.isValidNamespace(null)).isFalse();
    }
}

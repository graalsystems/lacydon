package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.KubernetesTarget;
import graal.systems.core.Tenant;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Where a managed warehouse is NEVER deployed (ADR 0100): explicit {@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}
 * refusals.
 */
class ManagedDatabaseRefusalTest {

    private static Infrastructure infrastructure(boolean trusted, String namespace) {
        KubernetesTarget target = new KubernetesTarget();
        target.setNamespace(namespace);
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId("inf-1");
        infrastructure.setTarget(target);
        infrastructure.setTrusted(trusted);
        infrastructure.setType("private");
        return infrastructure;
    }

    private static Optional<InternalException> refusal(Infrastructure infrastructure) {
        NamespaceUtils namespaces = new NamespaceUtils();
        namespaces.setRunNamespace("graal-run");
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        return RelayedWorkloads.managedDatabaseRefusal(tenant, infrastructure, namespaces);
    }

    private static void assertRefused(Optional<InternalException> refusal, String why) {
        assertThat(refusal).as(why).isPresent();
        assertThat(refusal.get().getError().getCode()).as(why).isEqualTo("INFRASTRUCTURE_WORKLOAD_UNSUPPORTED");
    }

    @Test
    @DisplayName("trusted infrastructure with its own namespace: accepted")
    void aTrustedOwnNamespaceIsAccepted() {
        assertThat(refusal(infrastructure(true, "team-data"))).isEmpty();
    }

    @Test
    @DisplayName("untrusted infrastructure: refused")
    void anUntrustedInfrastructureIsRefused() {
        assertRefused(refusal(infrastructure(false, "team-data")), "non trusted");
    }

    @Test
    @DisplayName("platform namespace or kube-*: refused")
    void thePlatformAndSystemNamespacesAreRefused() {
        for (String namespace : new String[]{"graal", "kube-system", "kube-public"}) {
            assertRefused(refusal(infrastructure(true, namespace)), namespace);
        }
    }

    @Test
    @DisplayName("graal-run, or no dedicated namespace (fallback to graal-run): refused, no Secret goes there")
    void theRunNamespaceIsRefused() {
        assertRefused(refusal(infrastructure(true, "graal-run")), "graal-run");
        assertRefused(refusal(infrastructure(true, null)), "without namespace");
    }

    @Test
    @DisplayName("global infrastructure (shared between tenants, type other than private): refused")
    void aSharedInfrastructureIsRefused() {
        Infrastructure shared = infrastructure(true, "team-data");
        shared.setType("global");
        assertRefused(refusal(shared), "global");
    }
}

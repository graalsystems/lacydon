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

/** Où un entrepôt géré n'est JAMAIS déployé (ADR 0100) : refus nommés {@code INFRASTRUCTURE_WORKLOAD_UNSUPPORTED}. */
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
    @DisplayName("infrastructure fiable avec namespace propre : acceptée")
    void aTrustedOwnNamespaceIsAccepted() {
        assertThat(refusal(infrastructure(true, "equipe-data"))).isEmpty();
    }

    @Test
    @DisplayName("infrastructure non fiable : refusée")
    void anUntrustedInfrastructureIsRefused() {
        assertRefused(refusal(infrastructure(false, "equipe-data")), "non fiable");
    }

    @Test
    @DisplayName("namespace de la plateforme ou kube-* : refusé")
    void thePlatformAndSystemNamespacesAreRefused() {
        for (String namespace : new String[]{"graal", "kube-system", "kube-public"}) {
            assertRefused(refusal(infrastructure(true, namespace)), namespace);
        }
    }

    @Test
    @DisplayName("graal-run, ou aucun namespace propre (repli sur graal-run) : refusé, aucun Secret n'y va")
    void theRunNamespaceIsRefused() {
        assertRefused(refusal(infrastructure(true, "graal-run")), "graal-run");
        assertRefused(refusal(infrastructure(true, null)), "sans namespace");
    }

    @Test
    @DisplayName("infrastructure globale (partagée entre locataires, type autre que private) : refusée")
    void aSharedInfrastructureIsRefused() {
        Infrastructure shared = infrastructure(true, "equipe-data");
        shared.setType("global");
        assertRefused(refusal(shared), "globale");
    }
}

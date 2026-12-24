package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.ManagedKdc;
import graal.systems.system.ManagedKdcPrincipal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lot KG2b: without {@code sso_users}, the list set on the KDC has no user principal — the image refuses a
 * {@code :sso} entry without PKINIT (exit 2), the pod would never be ready and the rollout that turns PKINIT off
 * would never end.
 */
class ManagedKdcUserPrincipalsTest {

    private static ManagedKdcPrincipal p(String name, String kind) {
        ManagedKdcPrincipal p = new ManagedKdcPrincipal();
        p.setName(name);
        p.setKind(kind);
        return p;
    }

    @Test
    @DisplayName("sso_users true: users as name:kvno:sso; false: removed, distinct generations, that of a KDC without users unchanged")
    void usersFollowSsoUsers() {
        List<ManagedKdcPrincipal> list = List.of(p("run/p1", ManagedKdcPrincipal.RUN), p("hive/hms", ManagedKdcPrincipal.SERVICE),
                p("alice", ManagedKdcPrincipal.USER));
        ManagedKdc kdc = new ManagedKdc();
        kdc.setRealm("ACME.GRAAL");
        kdc.setSsoUsers(true);
        assertThat(KubernetesManagedKdcSchedulerAdapter.principals(kdc, list)).isEqualTo("alice:1:sso hive/hms:1 run/p1:1");
        kdc.setSsoUsers(false);
        assertThat(KubernetesManagedKdcSchedulerAdapter.principals(kdc, list)).isEqualTo("hive/hms:1 run/p1:1");
        // A KG1 KDC (no user, PKINIT off): the same fingerprint as before KG2b — no rollout at the upgrade.
        List<ManagedKdcPrincipal> kg1 = List.of(p("run/p1", ManagedKdcPrincipal.RUN), p("hive/hms", ManagedKdcPrincipal.SERVICE));
        assertThat(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", KubernetesManagedKdcSchedulerAdapter.principals(kdc, kg1), false))
                .isEqualTo(KubernetesManagedKdcSchedulerAdapter.generation("ACME.GRAAL", KubernetesManagedKdcSchedulerAdapter.principals(kg1)));
    }
}

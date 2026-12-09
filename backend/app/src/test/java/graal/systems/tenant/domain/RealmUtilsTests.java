package graal.systems.tenant.domain;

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

import graal.systems.core.Tenant;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class RealmUtilsTests {

    @Test
    public void test() {
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom d'entreprise"))).isEqualTo("mon-nom-d-entreprise");
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom $  d'entreprise"))).isEqualTo("mon-nom-d-entreprise");
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom $ d d'entreprise"))).isEqualTo("mon-nom-d-d-entreprise");
    }

    private Tenant getTenant(String name) {
        Tenant tenant = new Tenant();
        tenant.setName(name);
        return tenant;
    }
}

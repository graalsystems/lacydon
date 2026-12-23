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
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom d'company"))).isEqualTo("mon-nom-d-company");
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom $  d'company"))).isEqualTo("mon-nom-d-company");
        assertThat(RealmUtils.generateRealmName(getTenant("Mon nom $ d d'company"))).isEqualTo("mon-nom-d-d-company");
    }

    private Tenant getTenant(String name) {
        Tenant tenant = new Tenant();
        tenant.setName(name);
        return tenant;
    }
}

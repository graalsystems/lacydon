package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.extension.LakeAccessListener;
import graal.systems.core.extension.LakeAccessPolicy;
import graal.systems.system.adapter.LakeCatalogAdapter;
import graal.systems.system.port.LakeAccessInputPort;
import org.springframework.beans.factory.BeanFactory;

/** The real manager over the beans of a test, for the tests of its neighbours. */
public final class LakeAccessManagers {

    private LakeAccessManagers() {
    }

    public static LakeAccessInputPort of(BeanFactory beans) {
        return new LakeAccessManager(beans.getBeanProvider(LakeCatalogAdapter.class), beans.getBeanProvider(LakeAccessPolicy.class),
                beans.getBeanProvider(LakeAccessListener.class));
    }
}

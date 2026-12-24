package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.system.DataStore;
import graal.systems.system.adapter.DataStoreRepositoryAdapter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An assignment on a MANAGED store (ADR 0120): {@code POST /assignments} with {@code resource_type: datastore}.
 *
 * <p>Measured on 2026-11-14 by {@code dev/smoke/datastores-bout-en-bout.sh} on the real graal-api: the Data Store
 * Contributor role set on ONE store for the identity of a low-code job returned 400 {@code WRONG_TYPE_PARAMETER}
 * ("resource_type is expected to be one of application, bridge, bucket, …, workspace, got value: datastore") — while
 * RBAC does evaluate {@code /datastore/*} on the store ({@code DataStoreManager}, low-code bindings) and
 * roles 0053-0055 exist. No identity could receive the permission to write into ONE store.</p>
 */
class ResourceRegistryBridgeTest {

    private static final Tenant TENANT = tenant();

    private static Tenant tenant() {
        Tenant t = new Tenant();
        t.setId("t1");
        return t;
    }

    @Test
    void aDataStoreIsAnAssignableResource() {
        DataStoreRepositoryAdapter dataStores = mock(DataStoreRepositoryAdapter.class);
        DataStore present = new DataStore();
        present.setId("ds-1");
        when(dataStores.findDataStoreById(TENANT, "ds-1")).thenReturn(Mono.just(present));
        when(dataStores.findDataStoreById(TENANT, "absent")).thenReturn(Mono.empty());

        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("dataStores", dataStores);
        ResourceRegistryBridge bridge = beans.createBean(ResourceRegistryBridge.class);

        assertThat(bridge.types()).contains(CommonActions.DATASTORE, CommonActions.DATAWAREHOUSE, CommonActions.BUCKET);
        StepVerifier.create(bridge.exists(TENANT, CommonActions.DATASTORE, "ds-1")).expectNext(true).verifyComplete();
        StepVerifier.create(bridge.exists(TENANT, CommonActions.DATASTORE, "absent")).expectNext(false).verifyComplete();
    }
}

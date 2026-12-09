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
 * Une affectation sur un magasin GÉRÉ (ADR 0120) : {@code POST /assignments} avec {@code resource_type: datastore}.
 *
 * <p>Mesuré le 2026-11-14 par {@code dev/smoke/datastores-bout-en-bout.sh} sur la vraie graal-api : le rôle Data Store
 * Contributor posé sur UN magasin pour l'identité d'un job low-code rendait 400 {@code WRONG_TYPE_PARAMETER}
 * (« resource_type is expected to be one of application, bridge, bucket, …, workspace, got value: datastore ») — alors
 * que le RBAC évalue bien {@code /datastore/*} sur le magasin ({@code DataStoreManager}, liaisons du low-code) et que les
 * rôles 0053-0055 existent. Aucune identité ne pouvait recevoir le droit d'écrire dans UN magasin.</p>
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

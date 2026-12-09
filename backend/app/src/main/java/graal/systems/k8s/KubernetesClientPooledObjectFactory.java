package graal.systems.k8s;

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

import graal.systems.core.KubernetesTarget;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.apache.commons.pool2.BaseKeyedPooledObjectFactory;
import org.apache.commons.pool2.PooledObject;
import org.apache.commons.pool2.impl.DefaultPooledObject;
import org.springframework.stereotype.Component;

@Component
public class KubernetesClientPooledObjectFactory extends BaseKeyedPooledObjectFactory<KubernetesTarget, KubernetesClient> {

    @Override
    public KubernetesClient create(KubernetesTarget target) {
        return null; // TODO
    }

    /**
     * Use the default PooledObject implementation.
     */
    @Override
    public PooledObject<KubernetesClient> wrap(KubernetesClient kubernetesClient) {
        return new DefaultPooledObject<>(kubernetesClient);
    }

    /**
     * When an object is returned to the pool.
     */
    @Override
    public void passivateObject(KubernetesTarget target, PooledObject<KubernetesClient> pooledObject) {
    }

    /**
     * When an object is destroyed to the pool.
     */
    @Override
    public void destroyObject(KubernetesTarget target, PooledObject<KubernetesClient> p) throws Exception {
        p.getObject().close();
    }
}

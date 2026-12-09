package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 LAYER4
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.FeatureDisabledException;
import graal.systems.core.Tenant;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.HadoopOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.test.StepVerifier;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Filet de l'ordonnanceur pour un job {@code hadoop} brut déjà stocké (type coupé le 2026-11-03) : 501
 * {@code job-type/hadoop} avant l'identité, le cluster et l'appel STS du staging — mesuré sur dev, cet appel
 * partait avant que Kyverno ne refuse l'init {@code fetch-job-xml}.
 */
class HadoopJobTypeCutSchedulerTest {

    @Test
    @DisplayName("run() d'un job hadoop : 501, sans toucher ni Kubernetes ni l'infrastructure ni l'identité")
    void runIs501BeforeAnything() {
        KubernetesClientFactory factory = Mockito.mock(KubernetesClientFactory.class);
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        IdentityRepositoryAdapter identities = Mockito.mock(IdentityRepositoryAdapter.class);
        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                Mockito.mock(JobManagerInputPort.class), factory, new FreemarkerRenderer(Optional.empty()),
                Mockito.mock(KubernetesUtils.class), Mockito.mock(LibraryManagerInputPort.class),
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, Mockito.mock(DeviceManagerInputPort.class), identities,
                Mockito.mock(InstanceTypeManagerInputPort.class), Mockito.mock(NamespaceUtils.class),
                Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        Job job = new Job();
        job.setId("job-id");
        job.setIdentityId("identity-id");
        job.setOptions(new HadoopOptions());
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");

        StepVerifier.create(scheduler.run(tenant, job, new JobRun(), List.of()))
                .verifyErrorSatisfies(e -> assertThat(e).isInstanceOfSatisfying(FeatureDisabledException.class,
                        f -> assertThat(f.getFeature()).isEqualTo(HadoopOptions.FEATURE)));
        Mockito.verifyNoInteractions(factory, infrastructures, identities);
    }
}

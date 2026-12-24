package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.InstanceType;
import graal.systems.system.adapter.InstanceTypeRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Lot L05 (F4.2): the instance type catalog is GLOBAL, written by the platform administrator
 * only, and a type still in use cannot be removed.
 */
class InstanceTypeCatalogueTest {

    private final InstanceTypeRepositoryAdapter repository = mock(InstanceTypeRepositoryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final InstanceTypeManager manager = new InstanceTypeManager(this.repository, this.rbac, unpriced());
    private final Tenant tenant = new Tenant();

    @SuppressWarnings("unchecked")
    static org.springframework.beans.factory.ObjectProvider<graal.systems.system.adapter.InstanceTypePriceAdapter> unpriced() {
        return mock(org.springframework.beans.factory.ObjectProvider.class);
    }

    @Test
    @DisplayName("anyone but the platform administrator: refused BEFORE reading the body, nothing written")
    void onlyThePlatformAdministratorWrites() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(false));
        boolean[] bodyRead = {false};
        Mono<InstanceType> body = Mono.fromSupplier(() -> {
            bodyRead[0] = true;
            return gpuType("Standard_GPU_X1_v1");
        });
        StepVerifier.create(this.manager.createInstanceType(this.tenant, body))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED")).verify();
        StepVerifier.create(this.manager.deleteInstanceTypeById(this.tenant, "Standard_GPU_X1_v1"))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("UNAUTHORIZED")).verify();
        assertThat(bodyRead[0]).isFalse();
        verify(this.repository, never()).createInstanceType(any());
        verify(this.repository, never()).deleteInstanceTypeById(anyString());
    }

    @Test
    @DisplayName("creation: writes a valid type; an id already taken or an absurd size → 400 INSTANCE_TYPE_INVALID")
    void creation() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        when(this.repository.findInstanceTypeById(any(), anyString())).thenReturn(Mono.empty());
        when(this.repository.createInstanceType(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        StepVerifier.create(this.manager.createInstanceType(this.tenant, Mono.just(gpuType("Standard_GPU_X1_v1"))))
                .assertNext(t -> assertThat(t.getGpus()).isEqualTo(1)).verifyComplete();

        when(this.repository.findInstanceTypeById(any(), anyString())).thenReturn(Mono.just(gpuType("Standard_GPU_X1_v1")));
        StepVerifier.create(this.manager.createInstanceType(this.tenant, Mono.just(gpuType("Standard_GPU_X1_v1"))))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("INSTANCE_TYPE_INVALID")).verify();

        InstanceType zero = gpuType("zero");
        zero.setCpus(0);
        assertThat(InstanceTypeManager.invalid(zero)).contains("cpus");
        InstanceType hostile = gpuType("a b; drop");
        assertThat(InstanceTypeManager.invalid(hostile)).contains("id");
        InstanceType memoryless = gpuType("Standard_X");
        memoryless.setGpus(0);
        assertThat(InstanceTypeManager.invalid(memoryless)).contains("gpu_memory");
    }

    @Test
    @DisplayName("deletion: a type named by a job, a run or a workspace → 400 INSTANCE_TYPE_IN_USE; unknown → 404")
    void deletion() {
        when(this.rbac.isPlatformAdministrator()).thenReturn(Mono.just(true));
        when(this.repository.findInstanceTypeById(any(), anyString())).thenReturn(Mono.just(gpuType("Standard_GPU_X1_v1")));
        when(this.repository.isInstanceTypeUsed("Standard_GPU_X1_v1")).thenReturn(Mono.just(true));
        StepVerifier.create(this.manager.deleteInstanceTypeById(this.tenant, "Standard_GPU_X1_v1"))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("INSTANCE_TYPE_IN_USE")).verify();
        verify(this.repository, never()).deleteInstanceTypeById(anyString());

        when(this.repository.isInstanceTypeUsed("Standard_GPU_X1_v1")).thenReturn(Mono.just(false));
        when(this.repository.deleteInstanceTypeById("Standard_GPU_X1_v1")).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.deleteInstanceTypeById(this.tenant, "Standard_GPU_X1_v1")).expectNextCount(1).verifyComplete();

        when(this.repository.findInstanceTypeById(any(), anyString())).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.deleteInstanceTypeById(this.tenant, "absent"))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("INSTANCE_TYPE_NOT_FOUND")).verify();
    }

    private static InstanceType gpuType(String id) {
        InstanceType type = new InstanceType();
        type.setId(id);
        type.setCpus(4);
        type.setFamily("gpu");
        type.setGeneration(1);
        type.setGpus(1);
        type.setGpuMemory(DataSize.ofGigabytes(16));
        type.setMemory(DataSize.ofGigabytes(16));
        type.setStorage(DataSize.ofGigabytes(64));
        return type;
    }
}

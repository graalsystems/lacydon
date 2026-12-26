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
import graal.systems.system.DataConnection;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.WorkflowRepositoryAdapter;
import graal.systems.system.port.ApplyManagerInputPort.Applied;
import graal.systems.system.port.DataConnectionManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Apply by name (lot L6, 2026-10-21): create then update, idempotent, without guessing in case of ambiguity. */
class ApplyManagerTest {

    private RbacService rbac;
    private JobManagerInputPort jobs;
    private DataConnectionManagerInputPort connections;
    private JobRepositoryAdapter jobRepo;
    private ApplyManager apply;
    private final Tenant tenant = new Tenant();
    private final Project project = new Project();
    private final List<Job> store = new ArrayList<>();
    private final List<DataConnection> connStore = new ArrayList<>();

    @BeforeEach
    void setUp() {
        this.tenant.setId("t1");
        this.project.setId("p1");
        this.rbac = Mockito.mock(RbacService.class);
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class), ArgumentMatchers.<Mono<Object>>any()))
                .thenAnswer(i -> i.getArgument(2));
        this.jobs = Mockito.mock(JobManagerInputPort.class);
        this.jobRepo = Mockito.mock(JobRepositoryAdapter.class);
        Mockito.when(this.jobRepo.findUserJobsByProjectAndName(ArgumentMatchers.any(), ArgumentMatchers.eq("p1"), ArgumentMatchers.anyString()))
                .thenAnswer(i -> Flux.fromIterable(this.store).filter(j -> j.getName().equals(i.getArgument(2))));
        Mockito.when(this.jobs.createJob(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(i -> {
            Job j = i.getArgument(2);
            j.setId(UUID.randomUUID().toString());
            j.setProjectId("p1");
            j.setOwner("alice");
            this.store.add(j);
            return Mono.just(j);
        });
        Mockito.when(this.jobs.updateJob(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(i -> {
            Job old = i.getArgument(1);
            Job next = i.getArgument(2);
            this.store.set(this.store.indexOf(old), next);
            return Mono.just(next);
        });
        this.connections = Mockito.mock(DataConnectionManagerInputPort.class);
        Mockito.when(this.connections.internalFindConnections(ArgumentMatchers.any(), ArgumentMatchers.eq("p1")))
                .thenAnswer(i -> Flux.fromIterable(this.connStore));
        Mockito.when(this.connections.createConnection(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(i ->
                ((Mono<DataConnection>) i.getArgument(2)).map(c -> {
                    c.setId(UUID.randomUUID().toString());
                    this.connStore.add(c);
                    return c;
                }));
        Mockito.when(this.connections.updateConnection(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.anyString(), ArgumentMatchers.any()))
                .thenAnswer(i -> {
                    DataConnection old = this.connStore.stream().filter(c -> c.getId().equals(i.getArgument(2))).findFirst().orElseThrow();
                    java.util.function.Function<DataConnection, Mono<DataConnection>> patch = i.getArgument(3);
                    return patch.apply(old).map(n -> {
                        n.setId(old.getId());
                        this.connStore.set(this.connStore.indexOf(old), n);
                        return n;
                    });
                });
        this.apply = new ApplyManager(this.rbac, this.jobs, Mockito.mock(WorkflowManagerInputPort.class), this.connections, this.jobRepo,
                Mockito.mock(WorkflowRepositoryAdapter.class), Mockito.mock(graal.systems.system.port.TriggerManagerInputPort.class),
                Mockito.mock(graal.systems.system.adapter.TriggerRepositoryAdapter.class));
    }

    private static Job job(String name, String image) {
        Job j = new Job();
        j.setName(name);
        j.setDescription(image);
        return j;
    }

    @Test
    @DisplayName("job: first apply creates (201), the second updates (200) the SAME object, without a duplicate")
    void jobCreateThenUpdate() {
        Applied<Job> first = this.apply.applyJob(this.tenant, this.project, "nightly", Mono.just(job(null, "v1"))).block();
        assertThat(first.created()).isTrue();
        assertThat(first.value().getName()).isEqualTo("nightly");
        assertThat(first.value().getScope()).isEqualTo("user");
        String id = first.value().getId();

        Applied<Job> second = this.apply.applyJob(this.tenant, this.project, "nightly", Mono.just(job("nightly", "v2"))).block();
        assertThat(second.created()).isFalse();
        assertThat(second.value().getId()).isEqualTo(id);
        assertThat(second.value().getOwner()).isEqualTo("alice");
        assertThat(second.value().getDescription()).isEqualTo("v2");

        Applied<Job> third = this.apply.applyJob(this.tenant, this.project, "nightly", Mono.just(job("nightly", "v2"))).block();
        assertThat(third.created()).isFalse();
        assertThat(this.store).hasSize(1);
        Mockito.verify(this.jobs, Mockito.times(1)).createJob(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("body name different from the path name: APPLY_NAME_MISMATCH refusal, nothing written")
    void nameMismatch() {
        StepVerifier.create(this.apply.applyJob(this.tenant, this.project, "nightly", Mono.just(job("other", "v1"))))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("other").hasMessageContaining("nightly")).verify();
        assertThat(this.store).isEmpty();
        assertThat(StandardErrorCodes.APPLY_NAME_MISMATCH.getCode()).isEqualTo("APPLY_NAME_MISMATCH");
    }

    @Test
    @DisplayName("two jobs of the same name: APPLY_AMBIGUOUS_NAME refusal, neither is overwritten")
    void ambiguous() {
        Job a = job("dup", "a");
        a.setId("a");
        Job b = job("dup", "b");
        b.setId("b");
        this.store.add(a);
        this.store.add(b);
        StepVerifier.create(this.apply.applyJob(this.tenant, this.project, "dup", Mono.just(job("dup", "c"))))
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("ambiguous")).verify();
        Mockito.verify(this.jobs, Mockito.never()).updateJob(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
        Mockito.verify(this.jobs, Mockito.never()).createJob(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("the write permission is checked BEFORE reading the body: a refusal does not consume it")
    void rightBeforeBody() {
        Mockito.when(this.rbac.doIfPermission(ArgumentMatchers.any(Tenant.class), ArgumentMatchers.any(graal.systems.security.rbac.Scope.class), ArgumentMatchers.<Mono<Object>>any()))
                .thenReturn(Mono.error(new SecurityException("denied")));
        boolean[] read = {false};
        StepVerifier.create(this.apply.applyJob(this.tenant, this.project, "nightly", Mono.fromSupplier(() -> {
            read[0] = true;
            return job("nightly", "v1");
        }))).expectError(SecurityException.class).verify();
        assertThat(read[0]).isFalse();
    }

    @Test
    @DisplayName("connection: create then update by name, secret referenced only")
    void connectionCreateThenUpdate() {
        DataConnection c1 = new DataConnection();
        c1.setSecretId("sec-1");
        c1.setHost("h1");
        Applied<DataConnection> first = this.apply.applyConnection(this.tenant, this.project, "warehouse", Mono.just(c1)).block();
        assertThat(first.created()).isTrue();
        String id = first.value().getId();
        DataConnection c2 = new DataConnection();
        c2.setName("warehouse");
        c2.setSecretId("sec-1");
        c2.setHost("h2");
        Applied<DataConnection> second = this.apply.applyConnection(this.tenant, this.project, "warehouse", Mono.just(c2)).block();
        assertThat(second.created()).isFalse();
        assertThat(second.value().getId()).isEqualTo(id);
        assertThat(second.value().getHost()).isEqualTo("h2");
        assertThat(this.connStore).hasSize(1);
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.yarn;

import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.system.Bridge;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * ADR 0054: the job of a bridge's applications, created at the first submission, passes the constraints of the
 * {@code job} table — {@code scope} is NOT NULL, and JobManager does not set it (400 "Parameter scope is mandatory" on dev).
 */
class YarnBridgeJobTest {

    @Test
    @DisplayName("the bridge job: user scope, identity, project, bridge and bridge bucket")
    void bridgeJobIsComplete() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Project project = new Project();
        project.setId("project-1");
        Bridge bridge = new Bridge();
        bridge.setId("bridge-1");
        bridge.setType("yarn");
        Metadata m = new Metadata();
        m.set(YarnApplications.META_BUCKET, "energie-demo");
        m.set(YarnApplications.META_INFRASTRUCTURE, "infra-1");
        m.set(YarnApplications.META_INSTANCE_TYPE, "D2");
        bridge.setMetadata(m);
        ProjectManagerInputPort projects = Mockito.mock(ProjectManagerInputPort.class);
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        Mockito.when(projects.findProjectById(tenant, "project-1")).thenReturn(Mono.just(project));
        ArgumentCaptor<Job> created = ArgumentCaptor.forClass(Job.class);
        Mockito.when(jobs.createJob(eq(tenant), eq(project), created.capture())).thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        YarnApplications apps = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "img", 600), null, null, projects, jobs, null);

        YarnBridgeTokens.Claims claims = new YarnBridgeTokens.Claims("energie-demo", "bridge-1", "project-1", "identity-1", 0, "t");
        apps.createJob(new YarnApplications.Caller(claims, tenant, bridge)).block();

        Job job = created.getValue();
        assertThat(job.getScope()).isEqualTo("user");
        assertThat(job.getIdentityId()).isEqualTo("identity-1");
        assertThat(job.getProjectId()).isEqualTo("project-1");
        assertThat(job.getBridgeId()).isEqualTo("bridge-1");
        assertThat(job.getLabels()).containsEntry(YarnApplications.LABEL_BUCKET, "energie-demo");
        Mockito.verify(jobs).createJob(any(), any(), any());
    }

    private static Job bridgeJob(String image) {
        graal.systems.system.BashOptions options = new graal.systems.system.BashOptions();
        options.setDockerImage(image);
        options.setLines(YarnApplications.LAUNCH_LINES);
        Job job = new Job();
        job.setId("job-1");
        job.setBridgeId("bridge-1");
        job.setOptions(options);
        return job;
    }

    private static YarnApplications.Caller caller(Tenant tenant) {
        Bridge bridge = new Bridge();
        bridge.setId("bridge-1");
        YarnBridgeTokens.Claims claims = new YarnBridgeTokens.Claims("energie-demo", "bridge-1", "project-1", "identity-1", 0, "t");
        return new YarnApplications.Caller(claims, tenant, bridge);
    }

    @Test
    @DisplayName("a bridge job created under an old image is realigned on graal-api's before submission")
    void aStaleBridgeJobFollowsTheCurrentImage() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        Mockito.when(jobs.findJobByJobId(tenant, "job-1")).thenReturn(Mono.just(bridgeJob("yarn-bridge:old")));
        ArgumentCaptor<Job> updated = ArgumentCaptor.forClass(Job.class);
        Mockito.when(jobs.updateJob(eq(tenant), any(), updated.capture())).thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        YarnApplications apps = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "yarn-bridge:courante", 600), null, null, null, jobs, null);

        Job job = apps.current(caller(tenant), bridgeJob("yarn-bridge:old")).block();

        assertThat(((graal.systems.system.BashOptions) job.getOptions()).getDockerImage()).isEqualTo("yarn-bridge:courante");
        assertThat(((graal.systems.system.BashOptions) updated.getValue().getOptions()).getDockerImage()).isEqualTo("yarn-bridge:courante");
        Mockito.verify(jobs).updateJob(eq(tenant), any(), any());
    }

    @Test
    @DisplayName("an up-to-date bridge job is not rewritten")
    void aCurrentBridgeJobIsNotRewritten() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        YarnApplications apps = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "yarn-bridge:courante", 600), null, null, null, jobs, null);

        Job job = apps.current(caller(tenant), bridgeJob("yarn-bridge:courante")).block();

        assertThat(((graal.systems.system.BashOptions) job.getOptions()).getDockerImage()).isEqualTo("yarn-bridge:courante");
        Mockito.verifyNoInteractions(jobs);
    }

    @Test
    @DisplayName("a refused realignment keeps the job as is and does not block submission")
    void aRefusedRealignmentKeepsTheJob() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        Mockito.when(jobs.findJobByJobId(tenant, "job-1")).thenReturn(Mono.just(bridgeJob("yarn-bridge:old")));
        Mockito.when(jobs.updateJob(eq(tenant), any(), any())).thenReturn(Mono.error(new IllegalStateException("refusal")));
        YarnApplications apps = new YarnApplications(null,
                new YarnBridgeSettings("graal-yarn-bridge:8032", 10020, 3600, "yarn-bridge:courante", 600), null, null, null, jobs, null);

        Job job = apps.current(caller(tenant), bridgeJob("yarn-bridge:old")).block();

        assertThat(job).isNotNull();
        assertThat(((graal.systems.system.BashOptions) job.getOptions()).getDockerImage()).isEqualTo("yarn-bridge:old");
    }
}

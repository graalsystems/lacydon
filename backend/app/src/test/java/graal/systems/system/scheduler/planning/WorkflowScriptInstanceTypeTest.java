// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.planning;

import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.Project;
import graal.systems.system.ScriptTask;
import graal.systems.system.Workflow;
import graal.systems.system.adapter.InstanceTypeRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.util.unit.DataSize;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2026-10-19 (dev) : le job géré d'une étape script n'avait pas de type d'instance, et job.yaml.ftl échouait
 * sur `job.options.instanceType` — toute étape script finissait « non lancée ». Elle prend désormais le plus
 * petit type d'instance du locataire.
 */
class WorkflowScriptInstanceTypeTest {

    private static InstanceType type(String id, double cpus, long mb) {
        InstanceType t = new InstanceType();
        t.setId(id);
        t.setCpus(cpus);
        t.setMemory(DataSize.ofMegabytes(mb));
        return t;
    }

    @Test
    @DisplayName("le job d'une étape script reçoit le plus petit type d'instance du locataire")
    void theScriptJobGetsTheSmallestInstanceType() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        JobRepositoryAdapter jobs = Mockito.mock(JobRepositoryAdapter.class);
        Mockito.when(jobs.findJobByJobId(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());
        ArgumentCaptor<Job> created = ArgumentCaptor.forClass(Job.class);
        Mockito.when(jobs.createJob(ArgumentMatchers.any(), ArgumentMatchers.any(Project.class), created.capture()))
                .thenAnswer(inv -> Mono.just(inv.getArgument(2)));
        InstanceTypeRepositoryAdapter instanceTypes = Mockito.mock(InstanceTypeRepositoryAdapter.class);
        Mockito.when(instanceTypes.findInstanceTypes(tenant)).thenReturn(Flux.just(
                type("grand", 2, 4096), type("D0", 0.25, 512), type("moyen", 0.25, 1024)));

        WorkflowScriptJobs scriptJobs = new WorkflowScriptJobs(jobs);
        scriptJobs.useInstanceTypes(instanceTypes);
        Workflow workflow = new Workflow();
        workflow.setId("wf-1");
        workflow.setProjectId("p-1");
        workflow.setName("preuve");
        ScriptTask task = new ScriptTask();
        task.setName("verif");
        task.setScript("echo ok");

        scriptJobs.upsert(tenant, workflow, task, Instant.parse("2026-10-19T00:00:00Z")).block();

        assertThat(((BashOptions) created.getValue().getOptions()).getInstanceType()).isEqualTo("D0");
    }
}

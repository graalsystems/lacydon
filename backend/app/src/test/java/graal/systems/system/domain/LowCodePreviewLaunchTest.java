// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Job;
import graal.systems.system.LowCodeOptions;
import graal.systems.system.LowCodePreview;
import graal.systems.system.LowCodePreviewRequest;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.LowCodePreviewRepositoryAdapter;
import graal.systems.system.port.JobManagerInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/** What a preview keeps of a launch that was refused or broke. */
class LowCodePreviewLaunchTest {

    @Test
    @DisplayName("the preview keeps the reason the API wrote, and hides any other failure")
    void launchFailureMessage() {
        assertThat(errorKeptFor(new IllegalStateException("Connection refused: db.internal/10.0.0.7:5432")))
                .isEqualTo("The launch failed for a reason internal to the platform");
        InternalException refusal = StandardErrorCodes.PREVIEW_INVALID.wrapAsException("no quota left");
        assertThat(errorKeptFor(refusal)).isEqualTo(refusal.getMessage());
    }

    @SuppressWarnings("unchecked")
    private static String errorKeptFor(RuntimeException failure) {
        LowCodePreviewRepositoryAdapter repository = Mockito.mock(LowCodePreviewRepositoryAdapter.class);
        JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
        ObjectProvider<JobManagerInputPort> provider = Mockito.mock(ObjectProvider.class);
        InstantFactory instants = Mockito.mock(InstantFactory.class);
        Mockito.when(provider.getObject()).thenReturn(jobs);
        Mockito.when(instants.now()).thenReturn(Instant.parse("2026-10-10T08:00:00Z"));
        LowCodeOptions options = new LowCodeOptions();
        options.setDefinition(JsonMapper.builder().build().readTree("{\"tasks\":[{\"id\":\"a\",\"type\":\"read\"}]}"));
        Job job = new Job();
        job.setId("job-1");
        job.setOptions(options);
        Mockito.when(jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.just(job));
        Mockito.when(jobs.createPreviewRun(any(), anyString(), any(), any(), anyString())).thenReturn(Mono.error(failure));
        ArgumentCaptor<LowCodePreview> saved = ArgumentCaptor.forClass(LowCodePreview.class);
        Mockito.when(repository.create(any(), any())).thenReturn(Mono.empty());
        Mockito.when(repository.update(any(), saved.capture())).thenReturn(Mono.empty());
        LowCodePreviewRequest request = new LowCodePreviewRequest();
        request.setTask("a");
        request.setInfrastructureId("infra-1");
        Tenant tenant = new Tenant();
        tenant.setId("acme");

        // The caller still receives the failure itself.
        assertThatThrownBy(() -> new LowCodePreviewManager(repository, provider, instants)
                .createPreview(tenant, "job-1", Mono.just(request)).block()).isSameAs(failure);

        assertThat(saved.getValue().getStatus()).isEqualTo("failed");
        return saved.getValue().getError();
    }
}

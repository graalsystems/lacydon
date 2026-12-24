// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.DefaultInstantFactory;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.Job;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.Collections;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A job's identity receives Job Reader on THIS job at its creation: its runs call the API back under
 * this identity (unseal.properties), and getFile requires /job/read. Without this permission, a job created by
 * agent-mcp launched runs that received 400 (measured on 2026-09-30).
 */
class JobIdentityReaderTest {

    private RbacService rbac;
    private JobManager manager;
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void setUp() {
        this.rbac = mock(RbacService.class);
        when(this.rbac.assign(any(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        when(this.rbac.assignForCurrentUser(any(), anyString(), anyString(), anyString())).thenReturn(Mono.empty());
        this.manager = new JobManager(new DefaultInstantFactory(), null, null, null, null, null, Collections.emptyList(), Collections.emptyList(),
                null, null, this.rbac, null, null, null, null, null, null, null, null, null, null, null);
        this.tenant.setId("energie-demo");
    }

    private static Job job(String identityId) {
        Job job = new Job();
        job.setId("job-1");
        job.setOwner("agent-1");
        job.setIdentityId(identityId);
        return job;
    }

    @Test
    @DisplayName("job created by a CLIENT token (agent): job-owner to the owner AND Job Reader to the identity")
    void clientCreatedJobGrantsJobReaderToItsIdentity() {
        InternalAuthentication agent = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, "agent-1", List.of(), false, null);
        Job job = job("identity-1");

        StepVerifier.create(this.manager.assignAfterCreation(this.tenant, agent, job, job)).expectNext(job).verifyComplete();

        verify(this.rbac).assign(this.tenant, CommonRoles.JOB_OWNER, "client", "agent-1", CommonActions.JOB, "job-1");
        verify(this.rbac).assign(this.tenant, CommonRoles.JOB_READER, "client", "identity-1", CommonActions.JOB, "job-1");
    }

    @Test
    @DisplayName("job created by a user: the identity also receives Job Reader")
    void userCreatedJobGrantsJobReaderToItsIdentity() {
        User claire = new User();
        claire.setId("claire");
        InternalAuthentication user = new InternalAuthentication("energie-demo", AuthenticationType.USER, claire, "claire", List.of(), false, null);
        Job job = job("identity-1");

        StepVerifier.create(this.manager.assignAfterCreation(this.tenant, user, job, job)).expectNext(job).verifyComplete();

        verify(this.rbac).assignForCurrentUser(this.tenant, CommonRoles.JOB_OWNER, CommonActions.JOB, "job-1");
        verify(this.rbac).assign(this.tenant, CommonRoles.JOB_READER, "client", "identity-1", CommonActions.JOB, "job-1");
    }

    @Test
    @DisplayName("job without an identity: no Job Reader assigned")
    void jobWithoutIdentityGrantsNothingMore() {
        InternalAuthentication agent = new InternalAuthentication("energie-demo", AuthenticationType.CLIENT, null, "agent-1", List.of(), false, null);
        Job job = job(null);

        StepVerifier.create(this.manager.assignAfterCreation(this.tenant, agent, job, job)).expectNext(job).verifyComplete();

        verify(this.rbac, never()).assign(any(), eq(CommonRoles.JOB_READER), anyString(), anyString(), anyString(), anyString());
    }
}

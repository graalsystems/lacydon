// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.CronSchedule;
import graal.systems.system.Crons;
import graal.systems.system.RunOnceSchedule;
import graal.systems.system.StandardErrorCodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ScheduleTargetTest {

    private final Tenant tenant = new Tenant();
    private final RbacService rbac = mock(RbacService.class);

    private static CronSchedule cron(String infrastructureId, String deviceId) {
        CronSchedule cron = new CronSchedule();
        cron.setCron(Crons.parse("0 6 * * *"));
        cron.setInfrastructureId(infrastructureId);
        cron.setDeviceId(deviceId);
        return cron;
    }

    @Test
    @DisplayName("setting an infrastructure one cannot read is refused with a 400 that names it; reading it is enough")
    void infrastructure() {
        when(this.rbac.hasPermission(any(), eq(Scope.of(CommonActions.INFRASTRUCTURE, "inf_b", CommonActions.INFRASTRUCTURE_READ)))).thenReturn(Mono.just(false));
        when(this.rbac.hasPermission(any(), eq(Scope.of(CommonActions.INFRASTRUCTURE, "inf_a", CommonActions.INFRASTRUCTURE_READ)))).thenReturn(Mono.just(true));
        StepVerifier.create(ScheduleTarget.check(this.rbac, this.tenant, null, cron("inf_b", null), StandardErrorCodes.WORKFLOW_INVALID))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).isInstanceOf(InternalException.class)
                        .hasMessageContaining("inf_b").hasMessageContaining("/infrastructure/read"))
                .verify();
        StepVerifier.create(ScheduleTarget.check(this.rbac, this.tenant, null, cron("inf_a", null), StandardErrorCodes.WORKFLOW_INVALID)).verifyComplete();
    }

    @Test
    @DisplayName("a device is read likewise; an unchanged target or a manual launch require nothing")
    void deviceUnchangedAndManual() {
        when(this.rbac.hasPermission(any(), eq(Scope.of(CommonActions.DEVICE, "dev_a", CommonActions.DEVICE_READ)))).thenReturn(Mono.just(false));
        StepVerifier.create(ScheduleTarget.check(this.rbac, this.tenant, null, cron(null, "dev_a"), StandardErrorCodes.JOB_INVALID))
                .expectError(InternalException.class).verify();
        StepVerifier.create(ScheduleTarget.check(this.rbac, this.tenant, cron("inf_b", null), cron("inf_b", null), StandardErrorCodes.JOB_INVALID)).verifyComplete();
        StepVerifier.create(ScheduleTarget.check(this.rbac, this.tenant, null, new RunOnceSchedule(), StandardErrorCodes.JOB_INVALID)).verifyComplete();
        verify(this.rbac, never()).hasPermission(any(), eq(Scope.of(CommonActions.INFRASTRUCTURE, "inf_b", CommonActions.INFRASTRUCTURE_READ)));
    }
}

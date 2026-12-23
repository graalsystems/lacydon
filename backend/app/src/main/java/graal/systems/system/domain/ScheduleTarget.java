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
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.CronSchedule;
import graal.systems.system.Schedule;
import graal.systems.system.StandardErrorCodes;
import org.apache.commons.lang3.StringUtils;
import reactor.core.publisher.Mono;

import java.util.Objects;

/**
 * The target of a cron schedule (infrastructure or device) must be READ by whoever sets it (2026-11-05): the due
 * runs then go under the system identity, and without this check {@code /job/edit} or {@code /workflow/edit} was
 * enough to run on an infrastructure that the author cannot target by hand (a manual launch requires
 * {@code /infrastructure/read}). Same rule as the target of a step ({@code WorkflowManager#checkTarget}).
 */
final class ScheduleTarget {

    private ScheduleTarget() {
    }

    /** At creation, or when the target changes: 400 {@code code} refusal that names the target and the permission. */
    static Mono<Void> check(RbacService rbacService, Tenant tenant, Schedule previous, Schedule next, StandardErrorCodes code) {
        if (!(next instanceof CronSchedule cron) || sameTarget(previous, cron)) {
            return Mono.empty();
        }
        if (StringUtils.isNotBlank(cron.getInfrastructureId())) {
            return require(rbacService, tenant, Scope.of(CommonActions.INFRASTRUCTURE, cron.getInfrastructureId(), CommonActions.INFRASTRUCTURE_READ),
                    code, "schedule: the caller cannot use infrastructure " + cron.getInfrastructureId() + " (/infrastructure/read)");
        }
        if (StringUtils.isNotBlank(cron.getDeviceId())) {
            return require(rbacService, tenant, Scope.of(CommonActions.DEVICE, cron.getDeviceId(), CommonActions.DEVICE_READ),
                    code, "schedule: the caller cannot use device " + cron.getDeviceId() + " (/device/read)");
        }
        return Mono.empty();
    }

    private static boolean sameTarget(Schedule previous, CronSchedule next) {
        return previous instanceof CronSchedule old
                && Objects.equals(old.getInfrastructureId(), next.getInfrastructureId())
                && Objects.equals(old.getDeviceId(), next.getDeviceId());
    }

    private static Mono<Void> require(RbacService rbacService, Tenant tenant, Scope scope, StandardErrorCodes code, String why) {
        return rbacService.hasPermission(tenant, scope)
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(() -> code.wrapAsException(why)))
                .then();
    }
}

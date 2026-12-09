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
 * La cible d'une planification cron (infrastructure ou device) se LIT par qui la pose (2026-11-05) : les échéances
 * partent ensuite sous l'identité système, et sans ce contrôle {@code /job/edit} ou {@code /workflow/edit} suffisait
 * à faire tourner des runs sur une infrastructure que l'auteur ne peut pas viser à la main (le lancement manuel exige
 * {@code /infrastructure/read}). Même règle que la cible d'une étape ({@code WorkflowManager#checkTarget}).
 */
final class ScheduleTarget {

    private ScheduleTarget() {
    }

    /** À la création, ou quand la cible change : refus 400 {@code code} qui nomme la cible et le droit. */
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

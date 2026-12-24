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
import graal.systems.system.Job;
import graal.systems.system.JobTask;
import graal.systems.system.OozieImportReport;
import graal.systems.system.OozieImportRequest;
import graal.systems.system.Project;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.Task;
import graal.systems.system.port.ApplyManagerInputPort;
import graal.systems.system.port.OozieImportInputPort;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The Oozie import (ADR 0105, lot H5): {@link OozieTranslator} (pure), then, outside a dry run, the idempotent
 * apply
 * BY NAME ({@link ApplyManagerInputPort}) — the jobs first, whose ids become the {@code ref} of the tasks, then
 * the
 * workflow. Reimporting updates the same objects. An error on a job (validation of its type) stops the import:
 * the
 * jobs already applied remain, and the corrected reimport updates them.
 */
@Service
@RequiredArgsConstructor(onConstructor = @__({@Autowired, @Lazy}))
public class OozieImportManager implements OozieImportInputPort {

    private final RbacService rbacService;
    private final ApplyManagerInputPort apply;

    @Override
    public Mono<OozieImportReport> importOozie(Tenant tenant, Project project, Mono<OozieImportRequest> body) {
        return this.rbacService.doIfPermission(tenant, Scope.of(CommonActions.PROJECT, project.getId(), CommonActions.PROJECT_EDIT),
                Mono.defer(() -> body
                        .switchIfEmpty(Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("body")))
                        .flatMap(request -> {
                            OozieTranslator.Translation translation;
                            try {
                                translation = OozieTranslator.translate(request);
                            } catch (IllegalArgumentException e) {
                                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(e.getMessage()));
                            }
                            if (translation.report().isDryRun()) {
                                return Mono.just(translation.report());
                            }
                            if (StringUtils.isBlank(request.getInstanceType())) {
                                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("instance_type"));
                            }
                            if (StringUtils.isBlank(request.getIdentityId())) {
                                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("identity_id"));
                            }
                            if (!targetSchedule(translation.workflow(), request.getInfrastructureId())) {
                                return Mono.error(StandardErrorCodes.MISSING_PARAMETER.wrapAsException("infrastructure_id"));
                            }
                            translation.jobs().forEach(job -> job.setIdentityId(request.getIdentityId()));
                            translation.workflow().setIdentityId(request.getIdentityId());
                            if (translation.jobs().isEmpty()) {
                                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                        "no action of the workflow is translated: nothing to apply (see the dry run)"));
                            }
                            return apply(tenant, project, translation);
                        })));
    }

    /**
     * The translated cron of a coordinator takes the infrastructure of the request: a scheduled workflow without a
     * target is
     * refused on write ({@link WorkflowDag#checkWritable}). False when one would be needed and it is missing.
     */
    static boolean targetSchedule(graal.systems.system.Workflow workflow, String infrastructureId) {
        if (!(workflow.getSchedule() instanceof graal.systems.system.CronSchedule cron)) {
            return true;
        }
        if (StringUtils.isBlank(infrastructureId)) {
            return false;
        }
        cron.setInfrastructureId(infrastructureId);
        return true;
    }

    private Mono<OozieImportReport> apply(Tenant tenant, Project project, OozieTranslator.Translation translation) {
        OozieImportReport report = translation.report();
        Map<String, String> ids = new LinkedHashMap<>();
        return Flux.fromIterable(translation.jobs())
                .concatMap(job -> this.apply.applyJob(tenant, project, job.getName(), Mono.just(job))
                        .doOnNext(applied -> {
                            Job value = applied.value();
                            ids.put(job.getName(), value.getId());
                            report.getJobs().stream().filter(j -> j.getName().equals(job.getName())).forEach(j -> {
                                j.setId(value.getId());
                                j.setCreated(applied.created());
                            });
                        }))
                .then(Mono.defer(() -> {
                    for (Task task : translation.workflow().getTasks()) {
                        if (task instanceof JobTask jobTask) {
                            jobTask.setRef(ids.get(jobTask.getRef()));
                        }
                    }
                    return this.apply.applyWorkflow(tenant, project, translation.workflow().getName(), Mono.just(translation.workflow()));
                }))
                .map(applied -> {
                    report.getWorkflow().setId(applied.value().getId());
                    report.getWorkflow().setCreated(applied.created());
                    return report;
                });
    }
}

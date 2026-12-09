package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.Action;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.JobSchedulerAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.*;
import graal.systems.core.SharedErrorCodes;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class ActionManager implements ActionManagerInputPort {

    private final SearchManagerInputPort searchManagerInputPort;
    private final JobSchedulerAdapter jobSchedulerAdapter;
    private final TenantRegistryAdapter tenantRegistryAdapter;
    private final LibraryManagerInputPort libraryManagerInputPort;
    private final ProjectManagerInputPort projectManagerInputPort;
    private final ModelManagerInputPort modelManagerInputPort;
    private final DataManagerInputPort dataManagerInputPort;

    @Override
    public Mono<Action> execute(Action action) {

        String tenantParameter = (String) action.getMetadata().any().get("tenant");
        switch (action.getType()) {
            case "clean-tenant":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.jobSchedulerAdapter.cleanTarget(tenant))
                        .thenReturn(action);
            case "prepare-tenant":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.jobSchedulerAdapter.prepareTarget(tenant))
                        .thenReturn(action);
            case "force-update-status":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.jobSchedulerAdapter.updateStatus(tenant))
                        .thenReturn(action);
            case "reindex":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.searchManagerInputPort.indexAll(tenant))
                        .thenReturn(action);
            case "prepare-libraries":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.libraryManagerInputPort.prepareLibraries(tenant))
                        .thenReturn(action);
            case "prepare-projects":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.projectManagerInputPort.prepareProjects(tenant))
                        .thenReturn(action);
            case "prepare-models":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.modelManagerInputPort.prepareModels(tenant))
                        .thenReturn(action);
            case "prepare-datalake":
                checkTenantParameter(tenantParameter);
                return this.tenantRegistryAdapter.findTenantById(tenantParameter)
                        .flatMap(tenant -> this.dataManagerInputPort.prepareDatalake(tenant))
                        .thenReturn(action);
            default:
                throw StandardErrorCodes.INVALID_ACTION.wrapAsException(action.getType());
        }
    }

    private void checkTenantParameter(String tenantParameter) {
        if (StringUtils.isBlank(tenantParameter)) {
            throw SharedErrorCodes.MISSING_PARAMETER.wrapAsException("tenant");
        }
    }
}

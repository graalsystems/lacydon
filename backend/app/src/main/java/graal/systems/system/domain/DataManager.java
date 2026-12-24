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

import graal.systems.core.Blob;
import graal.systems.system.File;
import graal.systems.system.StandardErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.security.rbac.Scope;
import graal.systems.system.adapter.DataStorageAdapter;
import graal.systems.system.port.DataManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class DataManager implements DataManagerInputPort {

    static final String DATALAKE_TYPE = "datalake-blob-storage-type";

    private final List<DataStorageAdapter> dataStorageAdapters;
    private final RbacService rbacService;

    /**
     * The lake holds what the whole tenant puts there (uploads, file outputs of SQL jobs) and has no resource of its
     * own: it asks for the bucket permissions ON THE TENANT. A permission on one bucket opens nothing here.
     */
    private static Scope onLake(Tenant tenant, String permission) {
        return Scope.of(CommonActions.TENANT, tenant.getId(), permission);
    }

    private DataStorageAdapter getAdapter(Tenant tenant) {
        DataStorageAdapter dataStorageAdapter = this.dataStorageAdapters.stream()
                .filter(e -> e.isSupported(tenant))
                .findFirst()
                .orElseThrow(() -> {
                    // The only lake refusal that did not go through TenantStorage.require: it named nothing
                    // (prod, 2026-10-30: SQL job failing, "Tenant is misconfigured", no line saying
                    // what). The type is not a secret: we say it.
                    Object type = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(DATALAKE_TYPE);
                    log.warn("Data lake of tenant {} not configured: metadata '{}' {}", tenant.getId(), DATALAKE_TYPE,
                            type == null ? "absent" : "is '" + type + "', no adapter (expected: s3)");
                    return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                });
        return dataStorageAdapter;
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, List<String> paths) {
        return this.rbacService.doIfPermission(tenant, onLake(tenant, CommonActions.BUCKET_DELETE),
                Mono.defer(() -> getAdapter(tenant).deleteFiles(tenant, paths)));
    }

    @Override
    public Mono<Void> prepareDatalake(Tenant tenant) {
        return getAdapter(tenant).prepareDatalake(tenant);
    }

    @Override
    public Mono<Void> ensureFolder(Tenant tenant, String folder) {
        return getAdapter(tenant).ensureFolder(tenant, folder);
    }

    @Override
    public Flux<File> getChildren(Tenant tenant, String path) {
        return this.rbacService.doIfPermission(tenant, onLake(tenant, CommonActions.BUCKET_READ),
                Flux.defer(() -> getAdapter(tenant).getChildren(tenant, path)));
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data) {
        return this.rbacService.doIfPermission(tenant, onLake(tenant, CommonActions.BUCKET_EDIT),
                Mono.defer(() -> getAdapter(tenant).uploadFile(tenant, path, data)));
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, String id) {
        return this.rbacService.doIfPermission(tenant, onLake(tenant, CommonActions.BUCKET_READ),
                Mono.defer(() -> getAdapter(tenant).downloadFile(tenant, id)));
    }

    /** Same conditions as the whole file (the lake of the request's tenant); only the read is bounded. */
    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return this.rbacService.doIfPermission(tenant, onLake(tenant, CommonActions.BUCKET_READ),
                Mono.defer(() -> getAdapter(tenant).downloadFile(tenant, id, range)));
    }
}

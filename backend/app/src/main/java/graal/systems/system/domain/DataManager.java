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

    private DataStorageAdapter getAdapter(Tenant tenant) {
        DataStorageAdapter dataStorageAdapter = this.dataStorageAdapters.stream()
                .filter(e -> e.isSupported(tenant))
                .findFirst()
                .orElseThrow(() -> {
                    // Le seul refus du lac qui ne passait pas par TenantStorage.require : il ne nommait rien
                    // (prod, 2026-10-30 : job SQL en échec, « Tenant is misconfigured », aucune ligne qui dise
                    // quoi). Le type n'est pas un secret : on le dit.
                    Object type = tenant.getMetadata() == null ? null : tenant.getMetadata().any().get(DATALAKE_TYPE);
                    log.warn("Lac de données du locataire {} non configuré : métadonnée « {} » {}", tenant.getId(), DATALAKE_TYPE,
                            type == null ? "absente" : "= « " + type + " », aucun adaptateur (attendu : s3)");
                    return StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException();
                });
        return dataStorageAdapter;
    }

    @Override
    public Mono<Void> deleteFiles(Tenant tenant, List<String> paths) {
        return getAdapter(tenant).deleteFiles(tenant, paths);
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
        return getAdapter(tenant).getChildren(tenant, path);
    }

    @Override
    public Mono<Void> uploadFile(Tenant tenant, String path, Flux<Blob> data) {
        return getAdapter(tenant).uploadFile(tenant, path, data);
    }

    @Override
    public Mono<Blob> downloadFile(Tenant tenant, String id) {
        return getAdapter(tenant).downloadFile(tenant, id);
    }

    /** Mêmes conditions que le fichier entier (le lac du locataire de la requête) ; seule la lecture est bornée. */
    @Override
    public Mono<graal.systems.core.BlobDownload> downloadFile(Tenant tenant, String id, graal.systems.core.ByteRange range) {
        return getAdapter(tenant).downloadFile(tenant, id, range);
    }
}

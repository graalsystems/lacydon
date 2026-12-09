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
import graal.systems.core.BlobMetadata;
import graal.systems.system.StandardErrorCodes;
import graal.systems.core.Tenant;
import graal.systems.system.adapter.LibraryBlobStorageAdapter;
import graal.systems.system.port.LibraryManagerInputPort;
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
public class LibraryManager implements LibraryManagerInputPort {

    private final List<LibraryBlobStorageAdapter> libraryBlobStorageAdapters;
    private final graal.systems.security.rbac.RbacService rbacService;
    private final graal.systems.system.adapter.LibraryOwnerRepositoryAdapter libraryOwners;
    private final graal.systems.core.date.InstantFactory instantFactory;

    /** L'utilisateur appelant, ou vide (jeton machine : identité, client). */
    private static Mono<String> callerUserId() {
        return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .map(org.springframework.security.core.context.SecurityContext::getAuthentication)
                .filter(graal.systems.core.InternalAuthentication.class::isInstance)
                .mapNotNull(a -> ((graal.systems.core.InternalAuthentication) a).getUser())
                .mapNotNull(graal.systems.core.User::getId);
    }

    @Override
    public Mono<Void> prepareLibraries(Tenant tenant) {
        return getAdapter(tenant).prepareLibraries(tenant);
    }

    @Override
    public Flux<BlobMetadata> findAllMetadata(Tenant tenant) {
        return getAdapter(tenant).findAllMetadata(tenant);
    }

    private LibraryBlobStorageAdapter getAdapter(Tenant tenant) {
        LibraryBlobStorageAdapter libraryBlobStorageAdapter = this.libraryBlobStorageAdapters.stream()
                .filter(e -> e.isSupported(tenant))
                .findFirst()
                .orElseThrow(() -> StandardErrorCodes.TENANT_CONFIGURATION_ERROR.wrapAsException());
        return libraryBlobStorageAdapter;
    }

    @Override
    public Mono<BlobMetadata> findMetadataForId(Tenant tenant, String libraryId) {
        return getAdapter(tenant).findMetadataForId(tenant, libraryId);
    }

    @Override
    public Flux<BlobMetadata> findMetadataForIds(Tenant tenant, List<String> ids) {
        return getAdapter(tenant).findMetadataForIds(tenant, ids);
    }

    @Override
    public Mono<Blob> downloadLibrary(Tenant tenant, String libraryId) {
        return getAdapter(tenant).downloadBlob(tenant, libraryId);
    }

    @Override
    public Mono<graal.systems.core.BlobDownload> downloadLibrary(Tenant tenant, String libraryId, graal.systems.core.ByteRange range) {
        return getAdapter(tenant).downloadBlob(tenant, libraryId, range);
    }

    @Override
    public Flux<BlobMetadata> uploadLibrary(Tenant tenant, Flux<Blob> data) {
        // dette 59 : l'utilisateur qui envoie est enregistré propriétaire, APRÈS le dépôt (la clé est
        // celle de l'objet). Un jeton machine n'enregistre personne : /tenant/admin seul supprimera.
        return callerUserId().map(java.util.Optional::of).defaultIfEmpty(java.util.Optional.empty())
                .flatMapMany(owner -> getAdapter(tenant).uploadLibrary(tenant, data)
                        .concatMap(m -> owner.isEmpty() || m.getKey() == null ? Mono.just(m)
                                : this.libraryOwners.recordOwner(tenant.getId(), m.getKey(), owner.get(), this.instantFactory.now())
                                .thenReturn(m)));
    }

    @Override
    /**
     * Balayage des écritures (2026-10-03) : tout utilisateur du locataire supprimait n'importe quelle
     * bibliothèque — le code qu'exécutent les jobs d'un autre. Désormais son propriétaire (enregistré à
     * l'envoi depuis la dette 59, {@code s_system.library_owner}) ou {@code /tenant/admin} ; une
     * bibliothèque d'avant n'a pas de propriétaire : {@code /tenant/admin} seul. Le dépôt reste ouvert :
     * sa clé est tirée au hasard, il n'écrase rien.
     */
    public Mono<Void> deleteLibraryById(Tenant tenant, String id) {
        Mono<Void> delete = Mono.defer(() -> getAdapter(tenant).deleteLibraryById(tenant, id)
                .then(this.libraryOwners.forget(tenant.getId(), id)));
        return Mono.zip(callerUserId().defaultIfEmpty(""), this.libraryOwners.findOwner(tenant.getId(), id).defaultIfEmpty(""))
                .flatMap(t -> !t.getT1().isEmpty() && t.getT1().equals(t.getT2()) ? delete
                        : this.rbacService.doIfPermission(tenant, graal.systems.security.rbac.CommonActions.TENANT, tenant.getId(),
                        graal.systems.security.rbac.CommonActions.TENANT_ADMIN, delete));
    }
}

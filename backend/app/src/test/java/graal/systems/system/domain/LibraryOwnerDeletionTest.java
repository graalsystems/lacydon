// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.core.AuthenticationType;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.User;
import graal.systems.core.date.InstantFactory;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.adapter.LibraryBlobStorageAdapter;
import graal.systems.system.adapter.LibraryOwnerRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Dette 59 (2026-10-03) : l'utilisateur qui envoie une bibliothèque en est le propriétaire et peut la
 * supprimer ; tout autre (et toute bibliothèque sans propriétaire enregistré) passe par /tenant/admin.
 */
class LibraryOwnerDeletionTest {

    private final LibraryBlobStorageAdapter storage = mock(LibraryBlobStorageAdapter.class);
    private final LibraryOwnerRepositoryAdapter owners = mock(LibraryOwnerRepositoryAdapter.class);
    private final RbacService rbac = mock(RbacService.class);
    private final InstantFactory clock = mock(InstantFactory.class);
    private final LibraryManager manager = new LibraryManager(List.of(this.storage), this.rbac, this.owners, this.clock);
    private final Tenant tenant = new Tenant();

    @BeforeEach
    void setUp() {
        this.tenant.setId("t");
        when(this.storage.isSupported(any())).thenReturn(true);
        when(this.storage.deleteLibraryById(any(), anyString())).thenReturn(Mono.empty());
        when(this.owners.forget(anyString(), anyString())).thenReturn(Mono.empty());
        when(this.owners.recordOwner(anyString(), anyString(), anyString(), any())).thenReturn(Mono.empty());
        when(this.clock.now()).thenReturn(Instant.parse("2026-10-03T10:00:00Z"));
        // le refus de /tenant/admin, tel que le rend RbacService
        when(this.rbac.doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class)))
                .thenReturn(Mono.error(new IllegalStateException("refusé")));
    }

    private static InternalAuthentication user(String id) {
        User u = new User();
        u.setId(id);
        return new InternalAuthentication("t", AuthenticationType.USER, u, id, List.of(), false, null);
    }

    private static InternalAuthentication machine() {
        return new InternalAuthentication("t", AuthenticationType.CLIENT, null, "client", List.of(), false, null);
    }

    @Test
    void theUploaderIsRecordedAsOwner() {
        BlobMetadata m = new BlobMetadata();
        m.setKey("lib-1");
        when(this.storage.uploadLibrary(any(), any())).thenReturn(Flux.just(m));
        StepVerifier.create(this.manager.uploadLibrary(this.tenant, Flux.<Blob>empty())
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("carole"))))
                .expectNext(m).verifyComplete();
        verify(this.owners).recordOwner("t", "lib-1", "carole", Instant.parse("2026-10-03T10:00:00Z"));
    }

    @Test
    void aMachineTokenRecordsNoOne() {
        BlobMetadata m = new BlobMetadata();
        m.setKey("lib-2");
        when(this.storage.uploadLibrary(any(), any())).thenReturn(Flux.just(m));
        StepVerifier.create(this.manager.uploadLibrary(this.tenant, Flux.<Blob>empty())
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(machine())))
                .expectNext(m).verifyComplete();
        verify(this.owners, never()).recordOwner(anyString(), anyString(), anyString(), any());
    }

    @Test
    void theOwnerDeletesWithoutTenantAdmin() {
        when(this.owners.findOwner("t", "lib-1")).thenReturn(Mono.just("carole"));
        StepVerifier.create(this.manager.deleteLibraryById(this.tenant, "lib-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("carole"))))
                .verifyComplete();
        verify(this.storage).deleteLibraryById(this.tenant, "lib-1");
        verify(this.owners).forget("t", "lib-1");
        verify(this.rbac, never()).doIfPermission(any(Tenant.class), anyString(), anyString(), anyString(), any(Mono.class));
    }

    @Test
    void anotherUserGoesThroughTenantAdmin() {
        when(this.owners.findOwner("t", "lib-1")).thenReturn(Mono.just("carole"));
        StepVerifier.create(this.manager.deleteLibraryById(this.tenant, "lib-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("bob"))))
                .verifyErrorMessage("refusé");
        verify(this.rbac).doIfPermission(eq(this.tenant), anyString(), eq("t"), eq("/tenant/admin"), any(Mono.class));
        verify(this.storage, never()).deleteLibraryById(any(), anyString());
    }

    @Test
    void aLibraryWithoutOwnerGoesThroughTenantAdmin() {
        when(this.owners.findOwner("t", "old")).thenReturn(Mono.empty());
        StepVerifier.create(this.manager.deleteLibraryById(this.tenant, "old")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(user("carole"))))
                .verifyErrorMessage("refusé");
        verify(this.storage, never()).deleteLibraryById(any(), anyString());
    }

    @Test
    void aMachineTokenGoesThroughTenantAdminEvenIfAnOwnerExists() {
        when(this.owners.findOwner("t", "lib-1")).thenReturn(Mono.just("carole"));
        StepVerifier.create(this.manager.deleteLibraryById(this.tenant, "lib-1")
                        .contextWrite(ReactiveSecurityContextHolder.withAuthentication(machine())))
                .verifyErrorMessage("refusé");
        verify(this.storage, never()).deleteLibraryById(any(), anyString());
    }
}

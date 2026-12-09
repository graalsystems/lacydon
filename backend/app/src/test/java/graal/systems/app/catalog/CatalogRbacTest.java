package graal.systems.app.catalog;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.*;
import graal.systems.core.date.InstantFactory;
import graal.systems.meta.adapter.DatabaseRepositoryAdapter;
import graal.systems.meta.adapter.FieldRepositoryAdapter;
import graal.systems.meta.adapter.LayerRepositoryAdapter;
import graal.systems.meta.adapter.TableRepositoryAdapter;
import graal.systems.meta.domain.MetaManager;
import graal.systems.security.rbac.AbstractRbacService;
import graal.systems.security.rbac.CommonRoles;
import graal.systems.security.rbac.Scope;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Le RBAC du catalogue (2026-09-30) : {@code MetaManager} n'appelait jamais {@code rbacService}.
 *
 * <p>La décision passe par le VRAI {@link AbstractRbacService} ; seule la source des affectations
 * est en mémoire, avec la même règle que la requête SQL de {@code R2DbcRoleRepositoryAdapterImpl} :
 * une affectation sur la ressource OU sur le locataire, et toujours DANS le locataire de l'appel.</p>
 */
class CatalogRbacTest {

    private static final String ALICE = "alice";   // lectrice du catalogue du locataire A
    private static final String BOB = "bob";       // administratrice du locataire B, rien sur A
    private static final String CAROL = "carol";   // propriétaire de la couche A1 seulement

    private final Tenant tenantA = tenant("locataire-a");
    private final Tenant tenantB = tenant("locataire-b");
    private final Layer layerA1 = layer("a1");
    private final Layer layerA2 = layer("a2");

    private LayerRepositoryAdapter layers;
    private DatabaseRepositoryAdapter databases;
    private InMemoryRbac rbac;
    private MetaManager meta;

    @BeforeEach
    void setUp() {
        this.layers = Mockito.mock(LayerRepositoryAdapter.class);
        this.databases = Mockito.mock(DatabaseRepositoryAdapter.class);
        TableRepositoryAdapter tables = Mockito.mock(TableRepositoryAdapter.class);
        FieldRepositoryAdapter fields = Mockito.mock(FieldRepositoryAdapter.class);
        InstantFactory instants = () -> Instant.parse("2026-09-30T12:00:00Z");
        this.rbac = new InMemoryRbac();
        this.meta = new MetaManager(this.layers, this.databases, tables, fields, instants, this.rbac,
                Mockito.mock(graal.systems.meta.adapter.GlossaryRepositoryAdapter.class));

        Mockito.when(this.layers.findLayers(this.tenantA)).thenReturn(Flux.just(this.layerA1, this.layerA2));
        Mockito.when(this.layers.findLayerByIdOrName(this.tenantA, "a1")).thenReturn(Mono.just(this.layerA1));
        Mockito.when(this.layers.findLayerByIdOrName(this.tenantB, "a1")).thenReturn(Mono.empty());
        Mockito.when(this.layers.createLayer(any(), any())).thenAnswer(i -> Mono.just(i.getArgument(1)));
        Mockito.when(this.layers.deleteLayerByIdOrName(any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.databases.findDatabases(this.tenantA, this.layerA1)).thenReturn(Flux.just(new Database()));
        Mockito.when(this.databases.createDatabase(any(), any(), any())).thenAnswer(i -> Mono.just(i.getArgument(2)));

        // Catalog Reader (0049) posé sur le locataire A : /catalog/read sur TOUT le locataire. Le Tenant
        // Member ne l'a plus depuis le 2026-10-02 (updates-0.9-tenant-member-without-catalog-read).
        this.rbac.grant(this.tenantA, ALICE, "tenant", this.tenantA.getId(), "/catalog/read");
        // Tenant Administrator (0001) de B : /* sur B, rien sur A.
        this.rbac.grant(this.tenantB, BOB, "tenant", this.tenantB.getId(), "/*");
        // Catalog Owner (0047) sur la couche A1.
        this.rbac.grant(this.tenantA, CAROL, "catalog", "a1", "/catalog/*");
    }

    @Test
    @DisplayName("un lecteur du locataire liste et lit, mais ne crée ni ne supprime")
    void readerReadsButDoesNotWrite() {
        StepVerifier.create(as(ALICE, this.tenantA, this.meta.findLayers(this.tenantA).collectList()))
                .assertNext(l -> assertThat(l).extracting(Layer::getId).containsExactly("a1", "a2")).verifyComplete();
        StepVerifier.create(as(ALICE, this.tenantA, this.meta.createLayer(this.tenantA, layer(null))))
                .verifyErrorMatches(CatalogRbacTest::refused);
        StepVerifier.create(as(ALICE, this.tenantA, this.meta.deleteLayerByIdOrName(this.tenantA, "a1")))
                .verifyErrorMatches(CatalogRbacTest::refused);
        StepVerifier.create(as(ALICE, this.tenantA, this.meta.createDatabase(this.tenantA, this.layerA1, new Database())))
                .verifyErrorMatches(CatalogRbacTest::refused);
        Mockito.verify(this.layers, Mockito.never()).createLayer(any(), any());
        Mockito.verify(this.databases, Mockito.never()).createDatabase(any(), any(), any());
    }

    @Test
    @DisplayName("ISOLATION : l'administrateur d'un locataire ne voit RIEN du catalogue d'un autre")
    void anotherTenantAdministratorSeesNothing() {
        // Même appel, au nom du locataire A, par un principal qui n'a d'affectation que dans B.
        StepVerifier.create(as(BOB, this.tenantA, this.meta.findLayers(this.tenantA).collectList()))
                .assertNext(l -> assertThat(l).isEmpty()).verifyComplete();
        StepVerifier.create(as(BOB, this.tenantA, this.meta.findLayerByIdOrName(this.tenantA, "a1")))
                .verifyErrorMatches(CatalogRbacTest::refused);
        StepVerifier.create(as(BOB, this.tenantA, this.meta.findDatabases(this.tenantA, this.layerA1).collectList()))
                .verifyErrorMatches(CatalogRbacTest::refused);
        StepVerifier.create(as(BOB, this.tenantA, this.meta.deleteLayerByIdOrName(this.tenantA, "a1")))
                .verifyErrorMatches(CatalogRbacTest::refused);
        Mockito.verify(this.layers, Mockito.never()).deleteLayerByIdOrName(any(), any());
        // Et dans son propre locataire, la couche de A n'existe pas : rien à lire, rien de créé
        // (la couche `default` n'est créée que pour le nom `default`).
        StepVerifier.create(as(BOB, this.tenantB, this.meta.findLayerByIdOrName(this.tenantB, "a1"))).verifyComplete();
    }

    @Test
    @DisplayName("un propriétaire de couche agit sur SA couche, pas sur la voisine")
    void layerOwnerIsScopedToItsLayer() {
        StepVerifier.create(as(CAROL, this.tenantA, this.meta.findLayers(this.tenantA).collectList()))
                .assertNext(l -> assertThat(l).extracting(Layer::getId).containsExactly("a1")).verifyComplete();
        StepVerifier.create(as(CAROL, this.tenantA, this.meta.createDatabase(this.tenantA, this.layerA1, new Database())))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(as(CAROL, this.tenantA, this.meta.createDatabase(this.tenantA, this.layerA2, new Database())))
                .verifyErrorMatches(CatalogRbacTest::refused);
    }

    @Test
    @DisplayName("créer une couche exige /catalog/create sur le locataire, et en donne la propriété au créateur")
    void layerCreationGrantsOwnership() {
        this.rbac.grant(this.tenantA, BOB, "tenant", this.tenantA.getId(), "/catalog/create");
        StepVerifier.create(as(BOB, this.tenantA, this.meta.createLayer(this.tenantA, layer(null))))
                .assertNext(l -> assertThat(this.rbac.assigned).containsExactly(
                        this.tenantA.getId() + "|" + CommonRoles.CATALOG_OWNER + "|user|" + BOB + "|catalog|" + l.getId()))
                .verifyComplete();
    }

    // --- outillage --------------------------------------------------------------------------

    private static boolean refused(Throwable e) {
        return e instanceof InternalException ie && "UNAUTHORIZED".equals(ie.getError().getCode());
    }

    private static <T> Mono<T> as(String userId, Tenant tenant, Mono<T> mono) {
        User user = new User();
        user.setId(userId);
        InternalAuthentication a = new InternalAuthentication(tenant.getId(), AuthenticationType.USER, user, userId, List.of(), false, null);
        return mono.contextWrite(ReactiveSecurityContextHolder.withAuthentication(a));
    }

    private static Tenant tenant(String id) {
        Tenant t = new Tenant();
        t.setId(id);
        return t;
    }

    private static Layer layer(String id) {
        Layer l = new Layer();
        l.setId(id);
        l.setName(id);
        return l;
    }

    /** Affectations en mémoire, même portée que la requête SQL : ressource OU locataire, DANS le locataire. */
    static final class InMemoryRbac extends AbstractRbacService {
        private final Map<String, List<String>> permissions = new HashMap<>();
        final List<String> assigned = new ArrayList<>();

        void grant(Tenant tenant, String user, String type, String id, String permission) {
            this.permissions.computeIfAbsent(tenant.getId() + "|" + user + "|" + type + "|" + id, k -> new ArrayList<>()).add(permission);
        }

        @Override
        public Mono<Boolean> hasPermission(Tenant tenant, Scope scope, String principalType, String principalId) {
            List<String> found = new ArrayList<>();
            found.addAll(this.permissions.getOrDefault(tenant.getId() + "|" + principalId + "|" + scope.getType() + "|" + scope.getId(), List.of()));
            found.addAll(this.permissions.getOrDefault(tenant.getId() + "|" + principalId + "|tenant|" + tenant.getId(), List.of()));
            return Mono.just(checkPermissions(scope.getPermission(), found));
        }

        @Override
        public Mono<Void> assign(Tenant tenant, String roleId, String principalType, String principalId, String resourceType, String resourceId) {
            this.assigned.add(String.join("|", tenant.getId(), roleId, principalType, principalId, resourceType, resourceId));
            return Mono.empty();
        }
    }
}

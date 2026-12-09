package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.RbacService;
import graal.systems.system.DataWarehouse;
import graal.systems.system.TrinoOptions;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageImpl;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static graal.systems.app.bridge.InternalCallTest.currentAuthentication;
import static graal.systems.app.bridge.InternalCallTest.tenant;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Revue de sécurité du 2026-10-20, défaut 1 : le droit qui décide des bornes min/max des statistiques est
 * CELUI de l'aperçu — {@code /datawarehouse/read} sur l'entrepôt trino de la plateforme — vérifié sous
 * l'identité de l'APPELANT ; seule la recherche de l'entrepôt passe par l'identité de la plateforme.
 */
class CatalogBridgesTest {

    final Tenant tenant = tenant("energie-demo");
    final List<Authentication> searchedAs = new ArrayList<>();
    final List<Authentication> checkedAs = new ArrayList<>();
    DataWarehouseManagerInputPort warehouses;
    RbacService rbac;
    TablePreviewAdapter bridge;

    static DataWarehouse trino(String id) {
        DataWarehouse w = new DataWarehouse();
        w.setId(id);
        w.setOptions(new TrinoOptions());
        return w;
    }

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        this.warehouses = mock(DataWarehouseManagerInputPort.class);
        this.rbac = mock(RbacService.class);
        // le droit : seul « lecteur-entrepot » porte /datawarehouse/read sur dw-1
        when(this.rbac.hasPermission(any(Tenant.class), eq(CommonActions.DATAWAREHOUSE), anyString(), eq(CommonActions.DATAWAREHOUSE_READ)))
                .thenAnswer(inv -> currentAuthentication().doOnNext(this.checkedAs::add)
                        .map(a -> "lecteur-entrepot".equals(a.getName()) && "dw-1".equals(inv.getArgument(2)))
                        .defaultIfEmpty(false));
        this.bridge = new CatalogBridges(mock(ObjectProvider.class), this.warehouses, new InternalCall("", "graal-internal", "platform-admin"),
                this.rbac, "iceberg").metaTablePreviewBridge();
    }

    void warehouses(DataWarehouse... found) {
        // ADR 0104 D3 : « le Trino du locataire » (le plus ancien dédié en marche), trouvé sous l'identité de la plateforme
        when(this.warehouses.findTenantTrino(any())).thenAnswer(inv -> currentAuthentication().doOnNext(this.searchedAs::add)
                .flatMap(a -> found.length == 0 ? reactor.core.publisher.Mono.<DataWarehouse>empty() : reactor.core.publisher.Mono.just(found[0]))
                .switchIfEmpty(reactor.core.publisher.Mono.defer(() -> found.length == 0 ? reactor.core.publisher.Mono.empty()
                        : reactor.core.publisher.Mono.just(found[0]))));
    }

    Boolean allows(String caller) {
        return this.bridge.allowsPreview(this.tenant)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(new TestingAuthenticationToken(caller, null)))
                .block(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("lecteur de l'entrepôt : vrai ; lecteur du seul catalogue : faux ; le droit est vérifié sous l'identité de l'APPELANT")
    void rightOfTheCaller() {
        warehouses(trino("dw-1"));
        assertThat(allows("lecteur-entrepot")).isTrue();
        assertThat(allows("lecteur-catalogue")).isFalse();
        assertThat(this.checkedAs).extracting(Authentication::getName).containsExactly("lecteur-entrepot", "lecteur-catalogue");
        assertThat(this.checkedAs).noneMatch(InternalAuthentication.class::isInstance);
        // la recherche de l'entrepôt, elle, sous l'identité de la plateforme (pour distinguer 501 et 403)
        assertThat(this.searchedAs).hasSize(2).allMatch(InternalAuthentication.class::isInstance);
    }

    @Test
    @DisplayName("pas d'entrepôt trino (pas d'aperçu possible) : faux, sans vérifier de droit")
    void noTrinoWarehouse() {
        warehouses();
        assertThat(allows("lecteur-entrepot")).isFalse();
        verify(this.rbac, never()).hasPermission(any(Tenant.class), anyString(), anyString(), anyString());
    }
}

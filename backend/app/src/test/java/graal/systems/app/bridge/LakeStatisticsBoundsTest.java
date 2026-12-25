package graal.systems.app.bridge;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.Tenant;
import graal.systems.core.catalog.TableEngine;
import graal.systems.core.catalog.TableStatistics;
import graal.systems.core.extension.LakeReader;
import graal.systems.core.extension.LakeRestrictions;
import graal.systems.meta.adapter.TablePreviewAdapter;
import graal.systems.system.LakeSession;
import graal.systems.system.port.LakeAccessInputPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ADR 0136: the min and max of a column are values of the table; they follow what the caller sees of it. */
class LakeStatisticsBoundsTest {

    private final Tenant tenant = new Tenant();
    private final TableEngine table = new TableEngine("iceberg", "t_t_a", "salaries");
    private final LakeAccessInputPort lake = mock(LakeAccessInputPort.class);

    private static TableStatistics stats() {
        return new TableStatistics("42", 15L, 2L, 0L, 2000L, List.of(), List.of(), List.of(
                new TableStatistics.ColumnStatistics("Salary", 1, 15L, 1L, null, 7L, "1200", "9900", 50L),
                new TableStatistics.ColumnStatistics("town", 2, 15L, 0L, null, null, "Amiens", "Toulon", 80L)), 2, true,
                Instant.parse("2026-10-20T10:00:00Z"));
    }

    private Mono<TableStatistics> seen(LakeRestrictions restrictions) {
        this.tenant.setId("t-a");
        when(this.lake.isGoverned()).thenReturn(true);
        when(this.lake.readerOf(any(), any())).thenReturn(Mono.just(new LakeReader("t-a", LakeReader.Type.CLIENT, "app-1", Set.of())));
        when(this.lake.restrictionsNaming(any(), any(), eq(this.table), eq(Set.of("Salary", "town"))))
                .thenReturn(restrictions == null ? Mono.error(new IllegalStateException("gone")) : Mono.just(restrictions));
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").claim("azp", "app-1").build();
        InternalAuthentication caller = new InternalAuthentication("t-a", AuthenticationType.CLIENT, null, jwt, List.of(), false, null);
        return bridge().visibleTo(this.tenant, this.table, stats()).contextWrite(ReactiveSecurityContextHolder.withAuthentication(caller));
    }

    @SuppressWarnings("unchecked")
    private TablePreviewAdapter bridge() {
        ObjectProvider<LakeAccessInputPort> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(this.lake);
        return new CatalogBridges(mock(ObjectProvider.class), null, null, null, "iceberg").metaTablePreviewBridge(provider);
    }

    private static List<String> bounds(TableStatistics statistics) {
        return statistics.columns().stream().filter(c -> c.min() != null || c.max() != null)
                .map(TableStatistics.ColumnStatistics::name).toList();
    }

    @Test
    @DisplayName("a masked column shows no bound, whatever its case; the others do")
    void maskedColumn() {
        TableStatistics seen = seen(new LakeRestrictions(List.of(), Map.of("salary", "NULL"))).block();
        assertThat(bounds(seen)).containsExactly("town");
        assertThat(seen.columns().get(0).nullCount()).isEqualTo(1L);
        ArgumentCaptor<LakeSession> session = ArgumentCaptor.forClass(LakeSession.class);
        org.mockito.Mockito.verify(this.lake).readerOf(any(), session.capture());
        assertThat(session.getValue().user()).isEqualTo("lake~client~app-1");
    }

    @Test
    @DisplayName("a row filter: no bound at all")
    void rowFilter() {
        assertThat(bounds(seen(new LakeRestrictions(List.of("town = 'Amiens'"), Map.of())).block())).isEmpty();
    }

    @Test
    @DisplayName("nothing hidden: unchanged; a failing module: no bound; no caller: no bound")
    void openFailingAndAnonymous() {
        assertThat(bounds(seen(LakeRestrictions.NONE).block())).containsExactly("Salary", "town");
        assertThat(bounds(seen(null).onErrorReturn(stats().withoutBounds()).block())).isEmpty();
        assertThat(bounds(bridge().visibleTo(this.tenant, this.table, stats()).block())).isEmpty();
    }

    @Test
    @DisplayName("without a module: unchanged, nothing asked")
    void noModule() {
        when(this.lake.isGoverned()).thenReturn(false);
        assertThat(bridge().visibleTo(this.tenant, this.table, stats()).block()).isEqualTo(stats());
        org.mockito.Mockito.verify(this.lake, org.mockito.Mockito.never()).restrictionsNaming(any(), any(), any(), any());
    }
}

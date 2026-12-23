package graal.systems.meta.domain;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.catalog.CatalogPrincipal;
import graal.systems.core.catalog.TableCertification;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The governance rules, one by one (2026-10-19). */
class CatalogGovernanceTest {

    static final Instant NOW = Instant.parse("2026-10-19T12:00:00Z");
    static final Instant BEFORE = Instant.parse("2026-10-01T12:00:00Z");

    @Test
    @DisplayName("tags: lowercase, no duplicates, bounded alphabet, 50 at most; empty → absent")
    void tags() {
        assertThat(CatalogGovernance.tags(List.of(" PII", "pii", "gold.2026", "dom:finance"))).containsExactly("pii", "gold.2026", "dom:finance");
        assertThat(CatalogGovernance.tags(List.of())).isNull();
        assertThatThrownBy(() -> CatalogGovernance.tags(List.of("two words"))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> CatalogGovernance.tags(List.of("x".repeat(65)))).isInstanceOf(InternalException.class);
        String[] many = new String[51];
        Arrays.setAll(many, i -> "t" + i);
        assertThatThrownBy(() -> CatalogGovernance.tags(List.of(many))).isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("certification: the server's author and date when the status changes, kept otherwise; status outside the list refused")
    void certification() {
        TableCertification asked = new TableCertification("certified", "ok", "usurpateur", Instant.EPOCH);
        TableCertification first = CatalogGovernance.certification(null, asked, "alice", NOW);
        assertThat(first).isEqualTo(new TableCertification("certified", "ok", "alice", NOW));
        TableCertification old = new TableCertification("certified", "ok", "alice", BEFORE);
        assertThat(CatalogGovernance.certification(old, new TableCertification("certified", "note changed", "bob", NOW), "bob", NOW))
                .as("same status: the original certification remains").isEqualTo(new TableCertification("certified", "note changed", "alice", BEFORE));
        assertThat(CatalogGovernance.certification(old, new TableCertification("deprecated", null, null, null), "bob", NOW))
                .isEqualTo(new TableCertification("deprecated", null, "bob", NOW));
        assertThat(CatalogGovernance.certification(old, null, "bob", NOW)).isNull();
        assertThatThrownBy(() -> CatalogGovernance.certification(null, new TableCertification("gold", null, null, null), "a", NOW))
                .isInstanceOf(InternalException.class);
    }

    @Test
    @DisplayName("field created by hand: the client's Trino type and position erased (only the engine sets them); kept on update")
    void manualFieldDropsEngineColumns() {
        graal.systems.meta.adapter.GlossaryRepositoryAdapter glossary = org.mockito.Mockito.mock(graal.systems.meta.adapter.GlossaryRepositoryAdapter.class);
        graal.systems.core.Tenant tenant = new graal.systems.core.Tenant();
        tenant.setId("t-a");
        graal.systems.core.Field asked = new graal.systems.core.Field();
        asked.setName("amount");
        asked.setTrinoType("varchar");
        asked.setPosition(0);
        asked.setStatus("dropped");
        graal.systems.core.Field created = CatalogGovernance.field(glossary, tenant, null, asked).block(java.time.Duration.ofSeconds(5));
        assertThat(created).isNotNull();
        assertThat(created.getTrinoType()).isNull();
        assertThat(created.getPosition()).isNull();
        assertThat(created.getStatus()).isEqualTo("active");

        graal.systems.core.Field old = new graal.systems.core.Field();
        old.setTrinoType("decimal(10,2)");
        old.setPosition(3);
        old.setStatus("active");
        graal.systems.core.Field patched = new graal.systems.core.Field();
        patched.setTrinoType("varchar");
        patched.setPosition(0);
        graal.systems.core.Field updated = CatalogGovernance.field(glossary, tenant, old, patched).block(java.time.Duration.ofSeconds(5));
        assertThat(updated).isNotNull();
        assertThat(updated.getTrinoType()).isEqualTo("decimal(10,2)");
        assertThat(updated.getPosition()).isEqualTo(3);
    }

    @Test
    @DisplayName("owner and stewards: user or group, non-empty identifier, no duplicates; classification: closed list")
    void principalsAndClassification() {
        assertThat(CatalogGovernance.principal("owner", new CatalogPrincipal("group", " g1 "))).isEqualTo(new CatalogPrincipal("group", "g1"));
        assertThatThrownBy(() -> CatalogGovernance.principal("owner", new CatalogPrincipal("robot", "x"))).isInstanceOf(InternalException.class);
        assertThatThrownBy(() -> CatalogGovernance.principal("owner", new CatalogPrincipal("user", " "))).isInstanceOf(InternalException.class);
        assertThat(CatalogGovernance.stewards(List.of(new CatalogPrincipal("user", "a"), new CatalogPrincipal("user", "a")))).hasSize(1);
        assertThat(CatalogGovernance.classification(" PII ")).isEqualTo("pii");
        assertThat(CatalogGovernance.classification("")).isNull();
        assertThatThrownBy(() -> CatalogGovernance.classification("top-secret")).isInstanceOf(InternalException.class);
    }
}

package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0113, follow-up 2: graal-api connects to the engine with the password of the CURRENT generation; it only moves to
 * the next candidate (previous generation, then 0) on an AUTHENTICATION refusal — the time it takes for an engine
 * being restarted to carry the new Secret. Any other error surfaces on the first try: no query is replayed.
 */
class EngineAccountCandidatesTest {

    private static SQLException unauthorized() {
        return new SQLException("Error executing query", new RuntimeException("Authentication failed: Unauthorized"));
    }

    @Test
    @DisplayName("current generation accepted: a single attempt")
    void theCurrentGenerationIsTriedFirstAndAlone() throws SQLException {
        List<String> tried = new ArrayList<>();
        String result = JdbcDataWarehouseSqlAdapter.withCandidates(List.of("g3", "g2", "g0"), p -> {
            tried.add(p);
            return "ok:" + p;
        });
        assertThat(result).isEqualTo("ok:g3");
        assertThat(tried).containsExactly("g3");
    }

    @Test
    @DisplayName("authentication refused: the next candidate; all refused: the last refusal is raised")
    void anAuthenticationRefusalTriesTheNext() throws SQLException {
        List<String> tried = new ArrayList<>();
        String result = JdbcDataWarehouseSqlAdapter.withCandidates(List.of("g3", "g2", "g0"), p -> {
            tried.add(p);
            if (!p.equals("g2")) {
                throw unauthorized();
            }
            return "ok:" + p;
        });
        assertThat(result).isEqualTo("ok:g2");
        assertThat(tried).containsExactly("g3", "g2");

        tried.clear();
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.withCandidates(List.of("g3", "g2"), p -> {
            tried.add(p);
            throw unauthorized();
        })).isInstanceOf(SQLException.class);
        assertThat(tried).containsExactly("g3", "g2");
    }

    @Test
    @DisplayName("any other error (wrong query, engine unreachable): raised at the first attempt, nothing is replayed")
    void anyOtherErrorIsNotRetried() {
        List<String> tried = new ArrayList<>();
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.withCandidates(List.of("g3", "g2"), p -> {
            tried.add(p);
            throw new SQLException("line 1:8: Table 'iceberg.t_acme.x' does not exist", "42000");
        })).hasMessageContaining("does not exist");
        assertThat(tried).containsExactly("g3");
        assertThat(JdbcDataWarehouseSqlAdapter.isAuthenticationFailure(unauthorized())).isTrue();
        assertThat(JdbcDataWarehouseSqlAdapter.isAuthenticationFailure(new SQLException("Connection refused", "08001"))).isFalse();
        assertThatThrownBy(() -> JdbcDataWarehouseSqlAdapter.withCandidates(List.of(), p -> "x")).isInstanceOf(IllegalArgumentException.class);
    }
}

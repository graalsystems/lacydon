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
 * ADR 0113, suite 2 : graal-api se connecte au moteur avec le mot de passe de la génération COURANTE ; il ne passe au
 * candidat suivant (génération précédente, puis 0) que sur un refus d'AUTHENTIFICATION — le temps qu'un moteur en cours
 * de redémarrage porte le nouveau Secret. Toute autre erreur remonte au premier essai : aucune requête n'est rejouée.
 */
class EngineAccountCandidatesTest {

    private static SQLException unauthorized() {
        return new SQLException("Error executing query", new RuntimeException("Authentication failed: Unauthorized"));
    }

    @Test
    @DisplayName("génération courante acceptée : un seul essai")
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
    @DisplayName("refus d'authentification : le candidat suivant ; tous refusés : le dernier refus remonte")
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
    @DisplayName("toute autre erreur (requête fausse, moteur injoignable) : remontée au premier essai, rien n'est rejoué")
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

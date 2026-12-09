package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.CommonActions;
import graal.systems.security.rbac.Scope;
import graal.systems.system.SearchHit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Les scopes de lecture d'un résultat de recherche (ADR 0043) : ceux des routes de son type. */
class SearchManagerTest {

    private static SearchHit hit(String type, String projectId, String layerId) {
        return new SearchHit(type, "id-1", "n", null, projectId, layerId, null, null);
    }

    @Test
    @DisplayName("chaque type se lit par les scopes de sa route ; un type inconnu n'a aucun scope")
    void readScopesFollowTheRoutes() {
        assertThat(SearchManager.readScopes(hit(SearchHit.PROJECT, null, null)))
                .containsExactly(Scope.of(CommonActions.PROJECT, "id-1", CommonActions.PROJECT_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.JOB, "p", null))).containsExactly(
                Scope.of(CommonActions.PROJECT, "p", CommonActions.PROJECT_READ),
                Scope.of(CommonActions.JOB, "id-1", CommonActions.JOB_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.WORKFLOW, "p", null)))
                .containsExactly(Scope.of(CommonActions.WORKFLOW, "id-1", CommonActions.WORKFLOW_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.INFRASTRUCTURE, null, null)))
                .containsExactly(Scope.of(CommonActions.INFRASTRUCTURE, "id-1", CommonActions.INFRASTRUCTURE_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.ENDPOINT, "p", null))).containsExactly(
                Scope.of(CommonActions.PROJECT, "p", CommonActions.ENDPOINT_READ),
                Scope.of(CommonActions.ENDPOINT, "id-1", CommonActions.ENDPOINT_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.TABLE, null, "cat")))
                .containsExactly(Scope.of(CommonActions.CATALOG, "cat", CommonActions.CATALOG_READ));
        assertThat(SearchManager.readScopes(hit(SearchHit.TABLE, null, null))).as("table sans catalogue : personne").isEmpty();
        assertThat(SearchManager.readScopes(hit("secret", null, null))).isEmpty();
        assertThat(SearchManager.readScopes(hit("user", null, null))).isEmpty();
    }

    @Test
    @DisplayName("aucun type sensible dans la liste des types cherchés")
    void noSensitiveType() {
        assertThat(SearchHit.TYPES).doesNotContain("secret", "identity", "user", "application", "identity-provider");
    }
}

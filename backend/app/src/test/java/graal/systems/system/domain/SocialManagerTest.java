package graal.systems.system.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.security.rbac.Scope;
import graal.systems.system.SocialResource;
import graal.systems.system.TimelineActivity;
import graal.systems.system.TimelineCursor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Les règles pures du volet social (feat/social, 2026-10-06) ; le bout en bout est dans {@code SocialContextTest}. */
class SocialManagerTest {

    private static SocialResource resource(String type, String parentId, String ancestorId) {
        return new SocialResource(type, "r", "nom", Instant.EPOCH, parentId == null ? null : "x", parentId, ancestorId == null ? null : "y", ancestorId);
    }

    @Test
    @DisplayName("le droit de lecture recopie celui des routes de chaque ressource")
    void readScopesMirrorTheReadRoutes() {
        assertThat(SocialManager.readScopes(resource(SocialResource.PROJECT, null, null)))
                .containsExactly(Scope.of("project", "r", "/project/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.JOB, "p", "p")))
                .containsExactly(Scope.of("project", "p", "/project/read"), Scope.of("job", "r", "/job/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.WORKFLOW, "p", "p")))
                .containsExactly(Scope.of("workflow", "r", "/workflow/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.EXPERIMENT, "p", "p")))
                .containsExactly(Scope.of("project", "p", "/experiment/read"), Scope.of("experiment", "r", "/experiment/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.ENDPOINT, "p", "p")))
                .containsExactly(Scope.of("project", "p", "/endpoint/read"), Scope.of("endpoint", "r", "/endpoint/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.CATALOG, null, null)))
                .containsExactly(Scope.of("catalog", "r", "/catalog/read"));
        // une base et une table se lisent par leur catalogue
        assertThat(SocialManager.readScopes(resource(SocialResource.DATABASE, "layer", "layer")))
                .containsExactly(Scope.of("catalog", "layer", "/catalog/read"));
        assertThat(SocialManager.readScopes(resource(SocialResource.TABLE, "db", "layer")))
                .containsExactly(Scope.of("catalog", "layer", "/catalog/read"));
        // une table orpheline (base disparue) : aucun scope, donc personne
        assertThat(SocialManager.readScopes(resource(SocialResource.TABLE, "db", null))).isEmpty();
    }

    @Test
    @DisplayName("aggregated : même auteur, même cible, même verbe ne font qu'une activité, la plus récente, avec times")
    void aggregation() {
        TimelineActivity a1 = activity("a1", "alice", "jobrun", "j1");
        TimelineActivity a2 = activity("a2", "alice", "jobrun", "j1");
        TimelineActivity b = activity("b", "bob", "jobrun", "j1");
        List<TimelineActivity> aggregated = SocialManager.aggregate(List.of(a1, b, a2));
        assertThat(aggregated).extracting(TimelineActivity::id).containsExactly("a1", "b");
        assertThat(aggregated.getFirst().data()).containsEntry("times", 2).containsEntry("activities", List.of("a1", "a2"));
        assertThat(aggregated.get(1).data()).containsEntry("times", 1);
    }

    @Test
    @DisplayName("X-Cursor : l'aller-retour est exact à la microseconde, une valeur forgée est refusée")
    void cursorRoundTrip() {
        Instant time = Instant.parse("2026-10-06T08:15:30.123456Z");
        TimelineCursor cursor = TimelineCursor.of(time, "0b6c7a4e-1f6b-4c43-9a4e-6d7f2c1b0a99");
        TimelineCursor decoded = TimelineCursor.decode(cursor.encode());
        assertThat(decoded.time()).isEqualTo(time);
        assertThat(decoded.id()).isEqualTo(cursor.id());
        assertThatThrownBy(() -> TimelineCursor.decode("pas-un-curseur")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TimelineCursor.decode(java.util.Base64.getUrlEncoder().encodeToString("v1|1|x' or 1=1".getBytes())))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static TimelineActivity activity(String id, String actor, String verb, String target) {
        return new TimelineActivity(id, "t", Instant.EPOCH, verb, actor, "job", target, "project", "p", "project", "p", Map.of("verb", verb), List.of());
    }
}

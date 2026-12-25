package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LakeSession.Principal;
import graal.systems.system.LakeSession.Use;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LakeSessionTest {

    @Test
    @DisplayName("every session is read back from its own name")
    void roundTrip() {
        for (Use use : Use.values()) {
            for (Principal principal : Principal.values()) {
                LakeSession session = new LakeSession(use, principal, "8f1c2d3e-app_1.x@y:z");
                assertThat(LakeSession.parse(session.user())).contains(session);
            }
        }
        // Written in the access rules of the engine: a change here must change them.
        assertThat(new LakeSession(Use.READ, Principal.USER, "u1").user()).isEqualTo("lake~user~u1");
        assertThat(new LakeSession(Use.PLAN, Principal.CLIENT, "app").user()).isEqualTo("plan~client~app");
        assertThat(new LakeSession(Use.WRITE, Principal.JOB, "j1").user()).isEqualTo("lakew~job~j1");
        assertThat(new LakeSession(Use.READ, Principal.ADMIN, "a").forUse(Use.PLAN).user()).isEqualTo("plan~admin~a");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"graal_reader", "lake", "lake~user", "lake~user~", "lake~user~u1~", "lake~user~u1~x", "~user~u1", "lake~root~u1",
            "LAKE~user~u1", "lake~USER~u1", "lakex~user~u1", " lake~user~u1", "lake~user~u 1", "lake~user~u1\n", "lake~user~é"})
    @DisplayName("any other name is nobody's")
    void unknownNames(String user) {
        assertThat(LakeSession.parse(user)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a~b", "a b", "a/b", "a\"b", "a\nb"})
    @DisplayName("an identifier that could be mistaken for something else is refused")
    void unsafeIdentifiers(String id) {
        assertThatThrownBy(() -> new LakeSession(Use.READ, Principal.USER, id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LakeSession(Use.READ, Principal.USER, "a".repeat(201))).isInstanceOf(IllegalArgumentException.class);
    }
}

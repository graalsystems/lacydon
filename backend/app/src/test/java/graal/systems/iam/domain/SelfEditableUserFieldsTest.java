package graal.systems.iam.domain;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Metadata;
import graal.systems.core.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La liste BLANCHE de {@code PATCH /users/{id}} sur soi-même (revue sécurité du 2026-12-06) : chaque champ de
 * {@link User} est rangé, soit modifiable par l'utilisateur lui-même, soit comparé et refusé sans
 * {@code /user/edit}. Un champ ajouté à {@code User} sans être rangé fait échouer ce test — sinon il serait
 * modifiable par soi-même sans que personne ne l'ait décidé... ou ignoré par la comparaison.
 */
class SelfEditableUserFieldsTest {

    private static String snake(String camel) {
        return camel.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase();
    }

    @Test
    @DisplayName("chaque champ de User est rangé : liste blanche, comparé, ou password (écriture seule)")
    void everyFieldIsClassified() {
        Set<String> fields = Arrays.stream(User.class.getDeclaredFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers()))
                .map(Field::getName).map(SelfEditableUserFieldsTest::snake)
                .collect(Collectors.toSet());
        Set<String> classified = new HashSet<>(UserManager.SELF_EDITABLE);
        classified.addAll(UserManager.NOT_SELF_EDITABLE.keySet());
        classified.add("password");
        assertThat(classified).containsExactlyInAnyOrderElementsOf(fields);
        assertThat(UserManager.SELF_EDITABLE).doesNotContainAnyElementsOf(UserManager.NOT_SELF_EDITABLE.keySet());
        assertThat(UserManager.SELF_EDITABLE).containsExactlyInAnyOrder("firstname", "lastname", "description");
    }

    @Test
    @DisplayName("le profil seul ne change rien d'interdit ; locked, username, email, origin, metadata sont nommés")
    void changesAreNamed() {
        User before = user();
        User profile = user();
        profile.setFirstname("Autre");
        profile.setLastname("Nom");
        profile.setDescription("d");
        profile.setPassword(null);
        assertThat(UserManager.notSelfEditableChanges(before, profile)).isEmpty();

        User after = user();
        after.setLocked(false);
        after.setUsername("alice");
        after.setEmail("alice@graal.test");
        after.setOrigin("local");
        after.getMetadata().set("scim_active", true);
        assertThat(UserManager.notSelfEditableChanges(before, after))
                .containsExactly("origin", "username", "email", "metadata", "locked");
    }

    private static User user() {
        Metadata metadata = new Metadata();
        metadata.set("external_id", "ext");
        metadata.set("scim_active", false);
        Instant at = Instant.parse("2026-12-06T10:00:00.123456Z");
        return User.builder().id("u").origin("scim").username("mallory").password("***************").remoteUserId("sub")
                .firstname("Mallory").lastname("M").email("m@graal.test").created(at).updated(at).metadata(metadata).locked(true).build();
    }
}

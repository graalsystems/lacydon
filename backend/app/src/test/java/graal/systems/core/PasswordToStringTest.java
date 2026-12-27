package graal.systems.core;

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

import static org.assertj.core.api.Assertions.assertThat;

class PasswordToStringTest {

    @Test
    @DisplayName("a user written to a log does not carry its password")
    void user() {
        User user = User.builder().username("admin").password("not-a-real-one").build();

        assertThat(user.toString()).contains("admin").doesNotContain("not-a-real-one");
    }

    @Test
    @DisplayName("a contact written to a log does not carry its password")
    void contact() {
        Contact contact = new Contact();
        contact.setFirstName("Claire");
        contact.setPassword("not-a-real-one");

        assertThat(contact.toString()).contains("Claire").doesNotContain("not-a-real-one");
    }
}

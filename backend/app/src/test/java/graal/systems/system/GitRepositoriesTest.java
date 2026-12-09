package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GitRepositoriesTest {

    @ParameterizedTest
    @ValueSource(strings = {"https://git.example.com/a.git?token=x", "https://git.example.com/a.git#frag",
            "https://git.example.com/a.git?"})
    void refusesQueryAndFragment(String url) {
        GitLibrary repository = new GitLibrary();
        repository.setUrl(url);
        assertThatThrownBy(() -> GitRepositories.check("options.repository", repository))
                .isInstanceOf(InternalException.class).hasMessageContaining("options.repository.url");
    }
}

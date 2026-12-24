package graal.systems.app.architecture;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.Guard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Guard
class RatchetTest {

    @Test
    @DisplayName("a list of violations that is not there is a failure, not an empty list")
    void aMissingListFails(@TempDir Path directory) {
        assertThatThrownBy(() -> Ratchet.check("Anything", directory.resolve("renamed.txt"), List.of()))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("does not exist");
    }
}

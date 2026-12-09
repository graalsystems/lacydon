package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class NativeJavaHomeTest {

    private String saved;

    @BeforeEach
    void save() {
        this.saved = System.getProperty("java.home");
    }

    @AfterEach
    void restore() {
        System.setProperty("java.home", this.saved);
    }

    @Test
    void onTheJvmNothingChanges() {
        NativeJavaHome.ensure(false, Optional.of("/opt/app/graal-api"));
        assertThat(System.getProperty("java.home")).isEqualTo(this.saved);
    }

    @Test
    void inTheNativeImageItIsTheBinaryDirectory() {
        System.clearProperty("java.home");
        NativeJavaHome.ensure(true, Optional.of("/opt/app/graal-api"));
        assertThat(System.getProperty("java.home")).isEqualTo("/opt/app");
    }

    @Test
    void withoutACommandItIsAFreshEmptyDirectoryNeverTheWorkingDirectory() throws Exception {
        System.clearProperty("java.home");
        NativeJavaHome.ensure(true, Optional.empty());
        Path home = Path.of(System.getProperty("java.home"));
        assertThat(home).isNotEqualTo(Path.of(System.getProperty("user.dir"))).isEmptyDirectory();
        Files.delete(home);
    }

    @Test
    void aJavaHomeAlreadySetIsKept() {
        System.setProperty("java.home", "/srv/jdk");
        NativeJavaHome.ensure(true, Optional.of("/opt/app/graal-api"));
        assertThat(System.getProperty("java.home")).isEqualTo("/srv/jdk");
    }
}

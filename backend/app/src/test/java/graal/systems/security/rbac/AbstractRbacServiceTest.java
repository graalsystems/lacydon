package graal.systems.security.rbac;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

public class AbstractRbacServiceTest {

    @Test
    public void test() {

        assertThat(AbstractRbacService.checkPermissions("/project/read", Arrays.asList("/job/read", "/secret/write"))).isFalse();
        assertThat(AbstractRbacService.checkPermissions("/project/read", Arrays.asList("/project/read", "/project/write"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/project/write", Arrays.asList("/project/*"))).isTrue();
        assertThat(AbstractRbacService.checkPermissions("/project/write", Arrays.asList("/*"))).isTrue();
    }
}

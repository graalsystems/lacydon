package graal.systems.common;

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

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;

public class SlugUtilsTests {

    @Test
    public void slug() {

        assertThat(SlugUtils.toSlug("Jobv 1")).isEqualTo("jobv-1");
        assertThat(SlugUtils.toSlug("é! 1")).isEqualTo("e-1");
        assertThat(SlugUtils.toSlug("é!_1")).isEqualTo("e-1");
        assertThat(SlugUtils.toSlug("it's a crème brûlée, isn't it")).isEqualTo("its-a-creme-brulee-isnt-it");
    }

    @Test
    public void text() {

        assertThat(SlugUtils.toText("Jobv 1")).isEqualTo("jobv1");
        assertThat(SlugUtils.toText("é! 1")).isEqualTo("e1");
        assertThat(SlugUtils.toText("é!_1")).isEqualTo("e1");
        assertThat(SlugUtils.toText("it's a crème brûlée, isn't it")).isEqualTo("itsacremebruleeisntit");
    }
}

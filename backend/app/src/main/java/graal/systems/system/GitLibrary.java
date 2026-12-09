package graal.systems.system;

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

import lombok.Data;

@Data
public class GitLibrary extends Library {
    // Full url of the repo ex https://github.com/tektoncd/catalog.git
    private String url;
    // Path in repo ex src/main/resources
    private String path;
    // Git revision to checkout, this can be commit SHA, branch or tag ex: aeb957601cf41c012be462827053a21a420befca, main, v0.38.2
    private String revision;

    private String username;
    private String password;

}

package graal.systems.system.json;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * S3 — decision 3 of the contract. Repository convention: the Java field stays in camelCase, the name on
 * the wire is set here ({@code executor_instance_type} of {@code LowCodeOptionsMixin} follows the same
 * rule).
 *
 * <p>{@code NON_EMPTY}: a graph whose {@code metadata} does not carry the key comes out exactly as
 * before, without {@code compatible_framework}. The addition is therefore invisible to callers that
 * do not ask for it.</p>
 */
public abstract class GraphMixin {

    @JsonProperty("compatible_framework")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private java.util.List<String> compatibleFramework;
}

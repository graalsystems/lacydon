package graal.systems.core.json;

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

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import graal.systems.core.Views;
import org.springframework.data.domain.Sort;

@JsonView(Views.Public.class)
public abstract class PageableMixin {

    @JsonProperty("number")
    abstract int getPageNumber();

    @JsonProperty("size")
    abstract int getPageSize();
}

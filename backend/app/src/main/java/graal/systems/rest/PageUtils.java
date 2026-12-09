package graal.systems.rest;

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

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.web.reactive.function.server.ServerRequest;

public abstract class PageUtils {

    public static Pageable getPageable(ServerRequest request) {
        int page = Integer.parseInt(request.queryParam(SharedRestConstants.PAGE_PARAMETER).orElse(SharedRestConstants.DEFAULT_PAGE_PARAMETER_VALUE));
        int pageSize = Integer.parseInt(request.queryParam(SharedRestConstants.SIZE_PARAMETER).orElse(SharedRestConstants.DEFAULT_SIZE_PARAMETER_VALUE));
        Pageable pageRequest = PageRequest.of(page, pageSize);
        return pageRequest;
    }
}

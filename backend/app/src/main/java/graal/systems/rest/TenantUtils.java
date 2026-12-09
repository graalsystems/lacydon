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

import graal.systems.core.SharedErrorCodes;
import org.apache.commons.lang3.StringUtils;
import org.springframework.web.reactive.function.server.ServerRequest;

public class TenantUtils {
    public static final String X_TENANT_ID = "X-Tenant";

    public static String getTenantId(ServerRequest request, boolean usePathVariable, boolean useQueryParam) {
        String tenantId;
        if (usePathVariable) {
            tenantId = request.pathVariable("tenant_id");
        } else if (useQueryParam) {
            tenantId = request.queryParam("tenant_id").orElse("");
        } else {
            tenantId = request.headers().firstHeader(X_TENANT_ID);
        }

        if (StringUtils.isBlank(tenantId)) {
            String message;
            if (usePathVariable) {
                message = ".../{:tenant_id}/...";
            } else if (useQueryParam) {
                message = "...?tenant_id=...";
            } else {
                message = "header('X-Tenant')";
            }
            throw SharedErrorCodes.MISSING_PARAMETER.wrapAsException(message);
        }
        return tenantId;
    }
}

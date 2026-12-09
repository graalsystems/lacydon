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

import graal.systems.core.AuthenticationType;
import graal.systems.core.InternalAuthentication;
import graal.systems.core.User;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithSecurityContextFactory;

public class WithMockInternalUserSecurityContextFactory implements WithSecurityContextFactory<WithMockInternalUser> {

    @Override
    public SecurityContext createSecurityContext(WithMockInternalUser withUser) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();

        User user = new User();
        user.setId(withUser.username());
        Authentication auth =
                new InternalAuthentication("tenantxxx", AuthenticationType.USER, user, null, null, false, null);
        context.setAuthentication(auth);
        return context;
    }
}


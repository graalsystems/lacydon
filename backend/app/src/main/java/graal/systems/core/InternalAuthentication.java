package graal.systems.core;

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

import lombok.Getter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.util.Assert;

import java.util.Collection;

public class InternalAuthentication extends AbstractAuthenticationToken {

    @Getter
    private final String tenantId;
    private final Object principal;
    @Getter
    private final User user;
    @Getter
    private final AuthenticationType type;
    @Getter
    private final boolean isAdmin;
    @Getter
    private final String clientIp;

    public InternalAuthentication(String tenantId, AuthenticationType type, User user, Object principal, Collection<? extends GrantedAuthority> authorities, boolean isAdmin, String clientIp) {
        super(authorities);
        Assert.notNull(type, "type cannot be null");
//        Assert.notNull(principal, "principal cannot be null");
        this.tenantId = tenantId;
        this.type = type;
        this.user = user;
        this.principal = principal;
        this.setAuthenticated(true);
        this.isAdmin = isAdmin;
        this.clientIp = clientIp;
    }

    public Object getPrincipal() {
        return this.principal;
    }

    public Object getCredentials() {
        return "";
    }
}

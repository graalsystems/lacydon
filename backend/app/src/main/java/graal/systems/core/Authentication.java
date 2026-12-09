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

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

@Data
@AllArgsConstructor
@NoArgsConstructor
public class Authentication {

    private String accessToken;

    private String userId;

    private String tenantId;

    private List<String> authorities = new ArrayList<String>();

    public Authentication withUserId(String id){
        this.setUserId(id);
        return this;
    }

    public Authentication withAccessToken(String token){
        this.setAccessToken(token);
        return this;
    }
    public Authentication addAuthorities(Collection<String> authorities){
        this.authorities.addAll(authorities);
        return this;
    }

}

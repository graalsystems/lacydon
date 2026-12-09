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

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SharedPublicUrlsUtils {

    public static final String DOT = ".";
    public static final String WILDCARD = "*";
    private final SharedPublicUrlsProperties sharedPublicUrlsProperties;

    // example for workspace: <<workspace>>--<<tenant>>.<<infrastructure>>.<<domain>>
    public String getHostFromInfrastructureWithPrefix(String tenant, String infrastructure, String prefix) {
        return prefix + "." + tenant + DOT + infrastructure + DOT + this.sharedPublicUrlsProperties.getDomain();
    }

    public String getUrlFromInfrastructureWithPrefix(String tenant, String infrastructure, String prefix) {
        return this.sharedPublicUrlsProperties.getProtocol() + "://" + this.getHostFromInfrastructureWithPrefix(tenant, infrastructure, prefix);
    }

    public String allFromDomain() {
        return this.sharedPublicUrlsProperties.getProtocol() + "://" + WILDCARD + this.sharedPublicUrlsProperties.getDomain();
    }

    public String all() {
        return WILDCARD;
    }
}

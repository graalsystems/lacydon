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

import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.TestPropertySource;

@Configuration
@ComponentScan("graal.systems.security")
@TestPropertySource(locations = "classpath:application.yml")
public class SpringConfig {

//    @Bean
//    public ReactiveAuthenticationManager authenticationManager() {
//        return new UselessReactiveAuthenticationManager();
//    }
}

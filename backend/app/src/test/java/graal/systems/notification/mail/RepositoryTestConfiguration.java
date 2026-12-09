package graal.systems.notification.mail;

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

import graal.systems.core.date.InstantFactory;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.temporal.ChronoField;

@Configuration
@ComponentScan(basePackageClasses = RepositoryTestConfiguration.class)
@TestPropertySource(locations = "classpath:application.yml")
@ImportAutoConfiguration({
        MailSenderAutoConfiguration.class
})
public class RepositoryTestConfiguration {

    @Bean
    public InstantFactory instantFactory() {
        return () -> Instant.now().with(ChronoField.NANO_OF_SECOND, 0);
    }
}





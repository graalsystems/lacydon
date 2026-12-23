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


import org.springframework.test.context.ActiveProfiles;
import graal.systems.notification.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.util.StreamUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;

/**
 * Sending an email through {@link SimpleMailMessageChannelAdapterImpl}, against an SMTP server SIMULATED
 * inside the process ({@link SmtpSink}). Before (debt 2), this test sent a real email to a personal
 * address, checked nothing, and never ran.
 */
@ActiveProfiles("mail-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class SimpleMailMessageRepositoryAdapterImplIntegrationTests {

    private static final SmtpSink SMTP = start();

    private static SmtpSink start() {
        try {
            return new SmtpSink();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @DynamicPropertySource
    static void smtp(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", SMTP::port);
        registry.add("spring.mail.properties.mail.smtp.auth", () -> "false");
        registry.add("spring.mail.properties.mail.smtp.starttls.enable", () -> "false");
    }

    @Autowired
    private SimpleMailMessageChannelAdapterImpl adapter;

    @Test
    public void sendMessage() throws IOException {
        Message message = new Message();
        String body = StreamUtils.copyToString(SimpleMailMessageRepositoryAdapterImplIntegrationTests.class.getClassLoader().getResourceAsStream("welcome.html"), StandardCharsets.UTF_8);
        message.setBody(body);
        message.setSubject("Welcome to graal");
        message.setTo("claire@example.test");
        message.setFrom("noreply@graal.systems");

        this.adapter.sendMessage(message, Optional.empty()).block();

        assertThat(SMTP.received()).singleElement().satisfies(received -> {
            assertThat(received.from()).contains("noreply@graal.systems");
            assertThat(received.to()).singleElement().satisfies(to -> assertThat(to).contains("claire@example.test"));
            assertThat(received.data()).contains("Subject: Welcome to graal").contains("text/html");
        });
    }
}

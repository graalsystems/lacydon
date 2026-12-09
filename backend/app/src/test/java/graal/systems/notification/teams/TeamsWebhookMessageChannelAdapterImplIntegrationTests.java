package graal.systems.notification.teams;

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

import java.util.Optional;

/**
 * L'envoi d'une carte Teams par {@link TeamsWebhookMessageChannelAdapterImpl}, contre un webhook
 * SIMULÉ dans le processus (serveur HTTP du JDK). Avant (dette 2), il postait vers un vrai webhook,
 * sans rien vérifier, et ne tournait jamais.
 */
@ActiveProfiles("teams-test")
@SpringBootTest
@ExtendWith({SpringExtension.class})
@ContextConfiguration(
        classes = RepositoryTestConfiguration.class)
public class TeamsWebhookMessageChannelAdapterImplIntegrationTests {

    private static final java.util.List<String> RECEIVED = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final com.sun.net.httpserver.HttpServer WEBHOOK = start();

    private static com.sun.net.httpserver.HttpServer start() {
        try {
            com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/webhook", exchange -> {
                RECEIVED.add(exchange.getRequestMethod() + " " + new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                exchange.sendResponseHeaders(200, 1);
                exchange.getResponseBody().write('1');
                exchange.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @org.springframework.test.context.DynamicPropertySource
    static void webhook(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("canals.teams.webhook", () -> "http://127.0.0.1:" + WEBHOOK.getAddress().getPort() + "/webhook");
    }

    @Autowired
    private TeamsWebhookMessageChannelAdapterImpl adapter;

    @Test
    public void sendMessage() {

        // Given

        // When
        Message message = new Message();
        message.setBody("""
                                                {
                                                    "@type": "MessageCard",
                                                    "@context": "http://schema.org/extensions",
                                                    "themeColor": "0076D7",
                                                    "summary": "${firstname} ${lastname} requested a new tenant",
                                                    "sections": [{
                                                        "activityTitle": "${firstname} ${lastname} requested a new tenant",
                                                        "activitySubtitle": "Review this tenant creation request",
                                                        "activityImage": "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAADwAAAA8CAMAAAANIilAAAABEVBMVEUAAAD////MzMzV1dXExMTS0tLGxsbJycnMzMzKysrMzMzQ0NDJycnLy8vMzMzNzc3JycnLy8vNzc3Ozs7KysrLy8vMzMzKysrLy8vNzc3Ly8vNzc3Ly8vLy8vLy8vLy8vMzMzNzc3Nzc3Ly8vMzMzNzc3Nzc3Ly8vLy8vMzMzMzMzNzc3Ly8vMzMzMzMzMzMzNzc3Ly8vMzMzMzMzMzMzMzMzNzc3Ly8vMzMzMzMzNzc3Ly8vMzMzMzMzMzMzMzMzNzc3Ly8vMzMzNzc3Ly8vMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMzMxeWXYDAAAAWnRSTlMAAQoMDRESExQYGRshIiMkJic4OTo7PD9AQkRNTk9TVFVWV15fYGFiZ2hpa2xtbm9wcXJ3eHl6gIiXmJmam6+wsbKzxcbHyODh4uPk5ebp6u3u7/D29/j7/P7venEiAAAAAWJLR0QB/wIt3gAAAeVJREFUSMfNl9lSwkAQRSMgi8giIAIiqOyLoIZFTRSCiIAKQkCx//9DLCDFknTITPLCfUv1nFSW23d6GGb/5AxniixbzISdlODJXUuElUTh1ktKmvIdUOgtZyJALbUhoBpWzVrseRdU9ZXYidpbsFOCTZ097YOGegE19mICmvq5xNn0DAg0S2Ns9BeINIsj7zsFQk39ctb6DsTq22VwCygkbLPXQKWtT275oIP7m06t4WvGHCfilcpGH+G9MD5mGBdOD9Y9lsdv/zSv8Xgtt4I7+IL6vFbHa+1VbgA9/OeR4HsdMJQ1DLITbizZg7EeeCRlLOiBwbGAw/rgswWcUvjqYanIvBqRLhReW6bhjdJXmOReK2LGflSLOG57XRWDOTX4GYPlj+3CWTf62PIPJvLsUsF5NShd8PgHM/SrDJlEnz2/jTTGi5GWLEmw10gY6Imh19X/z+ELuB0BmF1H7wCPXpfSV8roZar47UWeVwl9dsO35r6B7Ya5ooNj2z0j0LBNWcMdUmzuPfnmzgSIx4qJz8BAE8OiIkU2SqXwoImSDHFxtYjz97TYrk99+LRp/LGmVffI/JnQGrjNFbxLYMCaSY4JuTbSv1kT6THDU26ONrbiRslNecI5CiULLFtIhhx7eG77B/SJ+mDB5GxNAAAAAElFTkSuQmCC",
                                                        "facts": [{
                                                            "name": "Company",
                                                            "value": "${company}"
                                                        }, {
                                                            "name": "Contact",
                                                            "value": "${firstname} ${lastname}"
                                                        }, {
                                                            "name": "Email",
                                                            "value": "${email}"
                                                        }, {
                                                            "name": "Phone",
                                                            "value": "${phone}"
                                                        }, {
                                                            "name": "Payment method",
                                                            "value": "${payment_method}"
                                                        }],
                                                        "markdown": true
                                                    }],
                                                    "potentialAction": [{
                                                        "@type": "OpenUri",
                                                        "name": "View the ticket",
                                                        "targets": [{
                                                            "os": "default",
                                                            "uri": "${admin_url}/tenants/graal-admin/tickets/${ticket_id}"
                                                        }]
                                                    }]
                                                }
                
        """);
        message.setTo("internal");
        this.adapter.sendMessage(message, Optional.empty()).block();

        org.assertj.core.api.Assertions.assertThat(RECEIVED).singleElement()
                .satisfies(request -> org.assertj.core.api.Assertions.assertThat(request).startsWith("POST ").contains("MessageCard"));

        // Then
    }
}

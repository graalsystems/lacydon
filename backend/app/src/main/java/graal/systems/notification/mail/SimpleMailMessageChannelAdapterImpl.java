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

import graal.systems.core.Blob;
import graal.systems.core.reactive.Blocking;
import graal.systems.notification.Message;
import graal.systems.notification.adapter.MessageChannelAdapter;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import java.util.Optional;

@Service
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class SimpleMailMessageChannelAdapterImpl implements MessageChannelAdapter {

    private final JavaMailSender emailSender;

    @Override
    public boolean isSupported(String protocol) {
        return "mail".equals(protocol);
    }

    @Override
    public Mono<Message> sendMessage(Message message, Optional<Blob> attachment) {

        try {
            MimeMessage mimeMessage = this.emailSender.createMimeMessage();

            MimeMessageHelper helper = new MimeMessageHelper(mimeMessage, true);

            String from = message.getFrom();
            if (StringUtils.isBlank(from)) {
                from = "no-reply@graal.systems";
            }

            helper.setFrom(from);
            helper.setTo(message.getTo());
            helper.setSubject(message.getSubject());
            helper.setText(message.getBody(), true);

            // `send` ouvre une connexion SMTP et attend le serveur : c'est un appel bloquant. Il part
            // sur boundedElastic, jamais sur le fil qui s'abonne — la boucle d'evenements pour
            // POST /messages, le fil de l'appelant pour les ponts de notification (depuis C6).
            Mono<Message> sendMessage = Blocking.call(() -> {
                this.emailSender.send(mimeMessage);
                return message;
            });

            if (attachment.isPresent()) {
                Blob blob = attachment.get();
                String filename = blob.getMetadata().getFilename();

                // JavaMail relit la piece jointe (type, puis ecriture) : il lui faut une source qui
                // rende un flux neuf a chaque appel. Une InputStreamResource est refusee par
                // MimeMessageHelper (« Passed-in Resource contains an open stream »).
                return blob.toBytes().flatMap(bytes -> {
                    try {
                        helper.addAttachment(filename, new ByteArrayResource(bytes));
                        return sendMessage;
                    } catch (MessagingException e) {
                        return Mono.error(e);
                    }
                });

            }

            return sendMessage;

        } catch (Exception e) {
            return Mono.error(e);
        }
    }
}

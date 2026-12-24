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

            // `send` opens an SMTP connection and waits for the server: it is a blocking call. It goes
            // on boundedElastic, never on the subscribing thread — the event loop for
            // POST /messages, the caller's thread for the notification bridges (since C6).
            Mono<Message> sendMessage = Blocking.call(() -> {
                this.emailSender.send(mimeMessage);
                return message;
            });

            if (attachment.isPresent()) {
                Blob blob = attachment.get();
                String filename = blob.getMetadata().getFilename();

                // JavaMail re-reads the attachment (type, then write): it needs a source that
                // returns a fresh stream on each call. An InputStreamResource is refused by
                // MimeMessageHelper ("Passed-in Resource contains an open stream").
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

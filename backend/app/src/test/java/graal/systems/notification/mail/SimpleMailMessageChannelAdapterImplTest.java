package graal.systems.notification.mail;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.notification.Message;
import jakarta.mail.BodyPart;
import jakarta.mail.Multipart;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SMTP sending never executes on a non-blocking Reactor thread.
 *
 * <h2>The defect this test closes</h2>
 *
 * <p>{@code JavaMailSender.send} opens an SMTP connection and waits for the server: it is a
 * <strong>blocking</strong> call. It was wrapped in a {@code Mono.fromCallable} without
 * {@code subscribeOn}, hence executed on the subscribing thread. That thread is an event loop:
 * {@code reactor-http-nio-*} when {@code POST /api/v1/messages} arrives, and, since workstream C6,
 * the thread of the in-process bridges' caller ({@code NotificationBridges}) — the server loop or
 * the {@code reactor-tcp-nio-*} thread of the R2DBC driver, since signup goes through
 * {@code POST /tickets}. A slow SMTP server froze there everything the loop serves.</p>
 *
 * <h2>How it sees it</h2>
 *
 * <p>The fake {@code JavaMailSender} records, on each send, whether the current thread is a Reactor
 * non-blocking thread ({@link Schedulers#isInNonBlockingThread()}). The adapter is called
 * <strong>and</strong> subscribed from {@link Schedulers#parallel()}, which is one: without
 * {@code subscribeOn(boundedElastic)} the send stays there, and the test fails.</p>
 */
class SimpleMailMessageChannelAdapterImplTest {

    /** What the fake server saw: one send = one line. */
    private final List<SentMail> sentMails = new ArrayList<>();

    private record SentMail(String threadName, boolean nonBlockingThread, String subjectLine, List<String> attachments) {
    }

    /** {@code doSend}: the crossing point of all the {@code send}s, just before the SMTP transport. */
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl() {
        @Override
        protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
            for (MimeMessage mimeMessage : mimeMessages) {
                try {
                    // Like the real doSend before the transport: the headers (parts' Content-Type
                    // included) are only computed here.
                    mimeMessage.saveChanges();
                    List<String> pieces = new ArrayList<>();
                    attachments(mimeMessage.getContent(), pieces);
                    sentMails.add(new SentMail(Thread.currentThread().getName(),
                            Schedulers.isInNonBlockingThread(), mimeMessage.getSubject(), pieces));
                } catch (jakarta.mail.MessagingException | IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    };

    /** The file names of the message's parts, at any depth. */
    private static void attachments(Object content, List<String> pieces) throws jakarta.mail.MessagingException, IOException {
        if (content instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart part = multipart.getBodyPart(i);
                if (part.getFileName() != null) {
                    pieces.add(part.getFileName() + " " + part.getContentType().split(";")[0]
                            + " " + new String(part.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                }
                attachments(part.getContent(), pieces);
            }
        }
    }

    private final SimpleMailMessageChannelAdapterImpl adapter = new SimpleMailMessageChannelAdapterImpl(this.sender);

    private static Message message(String subject) {
        Message message = new Message();
        message.setFrom("no-reply@graal.systems");
        message.setTo("claire@energie.test");
        message.setSubject(subject);
        message.setBody("<p>Bonjour</p>");
        return message;
    }

    /** Called AND subscribed from a non-blocking thread, as from the event loop. */
    private static Message fromANonBlockingThread(Mono<Message> sending) {
        return Mono.defer(() -> sending).subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("an email without an attachment leaves on a thread that is allowed to block")
    void aMailLeavesTheEventLoop() {
        Message sent = fromANonBlockingThread(Mono.defer(
                () -> this.adapter.sendMessage(message("Bienvenue"), Optional.empty())));

        assertThat(sent.getSubject()).isEqualTo("Bienvenue");
        assertThat(this.sentMails).hasSize(1);
        assertThat(this.sentMails.getFirst().nonBlockingThread())
                .as("SMTP send on the non-blocking thread “%s”", this.sentMails.getFirst().threadName())
                .isFalse();
        assertThat(this.sentMails.getFirst().threadName()).startsWith("boundedElastic-");
    }

    @Test
    @DisplayName("an attached invoice does not bring the send back onto the thread that read the attachment")
    void aMailWithAnAttachmentLeavesTheEventLoopToo() {
        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("invoice.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        byte[] bytes = "%PDF-1.7 invoice".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        Message sent = fromANonBlockingThread(Mono.defer(
                () -> this.adapter.sendMessage(message("Invoice"), Optional.of(pdf))));

        assertThat(sent.getSubject()).isEqualTo("Invoice");
        assertThat(this.sentMails).hasSize(1);
        // Before the fix, the attachment went through an InputStreamResource, which
        // MimeMessageHelper refuses: no email with an invoice ever went out.
        assertThat(this.sentMails.getFirst().attachments()).containsExactly("invoice.pdf application/pdf %PDF-1.7 invoice");
        assertThat(this.sentMails.getFirst().nonBlockingThread())
                .as("SMTP send on the non-blocking thread “%s”", this.sentMails.getFirst().threadName())
                .isFalse();
        assertThat(this.sentMails.getFirst().threadName()).startsWith("boundedElastic-");
    }
}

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
 * L'envoi SMTP ne s'execute jamais sur un fil non bloquant de Reactor.
 *
 * <h2>Le defaut que ce test ferme</h2>
 *
 * <p>{@code JavaMailSender.send} ouvre une connexion SMTP et attend le serveur : c'est un appel
 * <strong>bloquant</strong>. Il etait enveloppe dans un {@code Mono.fromCallable} sans
 * {@code subscribeOn}, donc execute sur le fil qui s'abonne. Ce fil est une boucle d'evenements :
 * {@code reactor-http-nio-*} quand {@code POST /api/v1/messages} arrive, et, depuis le chantier C6,
 * le fil de l'appelant des ponts in-process ({@code NotificationBridges}) — la boucle du serveur ou
 * le fil {@code reactor-tcp-nio-*} du pilote R2DBC, puisque l'inscription passe par
 * {@code POST /tickets}. Un serveur SMTP lent y gelait tout ce que la boucle sert.</p>
 *
 * <h2>Comment il le voit</h2>
 *
 * <p>Le faux {@code JavaMailSender} note, a chaque envoi, si le fil courant est un fil non bloquant
 * de Reactor ({@link Schedulers#isInNonBlockingThread()}). L'adaptateur est appele
 * <strong>et</strong> souscrit depuis {@link Schedulers#parallel()}, qui en est un : sans
 * {@code subscribeOn(boundedElastic)} l'envoi y reste, et le test echoue.</p>
 */
class SimpleMailMessageChannelAdapterImplTest {

    /** Ce que le faux serveur a vu : un envoi = une ligne. */
    private final List<Envoi> envois = new ArrayList<>();

    private record Envoi(String fil, boolean filNonBloquant, String sujet, List<String> piecesJointes) {
    }

    /** {@code doSend} : le point de passage de tous les {@code send}, juste avant le transport SMTP. */
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl() {
        @Override
        protected void doSend(MimeMessage[] mimeMessages, Object[] originalMessages) {
            for (MimeMessage mimeMessage : mimeMessages) {
                try {
                    // Comme le vrai doSend avant le transport : les en-tetes (Content-Type des
                    // parties compris) ne sont calcules qu'ici.
                    mimeMessage.saveChanges();
                    List<String> pieces = new ArrayList<>();
                    piecesJointes(mimeMessage.getContent(), pieces);
                    envois.add(new Envoi(Thread.currentThread().getName(),
                            Schedulers.isInNonBlockingThread(), mimeMessage.getSubject(), pieces));
                } catch (jakarta.mail.MessagingException | IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
    };

    /** Les noms de fichier des parties du message, a toute profondeur. */
    private static void piecesJointes(Object contenu, List<String> pieces) throws jakarta.mail.MessagingException, IOException {
        if (contenu instanceof Multipart multipart) {
            for (int i = 0; i < multipart.getCount(); i++) {
                BodyPart partie = multipart.getBodyPart(i);
                if (partie.getFileName() != null) {
                    pieces.add(partie.getFileName() + " " + partie.getContentType().split(";")[0]
                            + " " + new String(partie.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                }
                piecesJointes(partie.getContent(), pieces);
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

    /** Appele ET souscrit depuis un fil non bloquant, comme depuis la boucle d'evenements. */
    private static Message depuisUnFilNonBloquant(Mono<Message> envoi) {
        return Mono.defer(() -> envoi).subscribeOn(Schedulers.parallel()).block();
    }

    @Test
    @DisplayName("un courriel sans piece jointe part sur un fil qui a le droit de bloquer")
    void aMailLeavesTheEventLoop() {
        Message sent = depuisUnFilNonBloquant(Mono.defer(
                () -> this.adapter.sendMessage(message("Bienvenue"), Optional.empty())));

        assertThat(sent.getSubject()).isEqualTo("Bienvenue");
        assertThat(this.envois).hasSize(1);
        assertThat(this.envois.getFirst().filNonBloquant())
                .as("envoi SMTP sur le fil non bloquant « %s »", this.envois.getFirst().fil())
                .isFalse();
        assertThat(this.envois.getFirst().fil()).startsWith("boundedElastic-");
    }

    @Test
    @DisplayName("une facture jointe ne ramene pas l'envoi sur le fil qui a lu la piece jointe")
    void aMailWithAnAttachmentLeavesTheEventLoopToo() {
        ByteBufferBlob pdf = new ByteBufferBlob();
        BlobMetadata metadata = new BlobMetadata();
        metadata.setFilename("facture.pdf");
        metadata.setContentType(MimeTypeUtils.parseMimeType("application/pdf"));
        pdf.setMetadata(metadata);
        byte[] bytes = "%PDF-1.7 facture".getBytes(StandardCharsets.UTF_8);
        pdf.setData(Flux.just(DefaultDataBufferFactory.sharedInstance.wrap(bytes)));

        Message sent = depuisUnFilNonBloquant(Mono.defer(
                () -> this.adapter.sendMessage(message("Facture"), Optional.of(pdf))));

        assertThat(sent.getSubject()).isEqualTo("Facture");
        assertThat(this.envois).hasSize(1);
        // Avant le correctif, la piece jointe passait par une InputStreamResource, que
        // MimeMessageHelper refuse : aucun courriel avec facture n'est jamais parti.
        assertThat(this.envois.getFirst().piecesJointes()).containsExactly("facture.pdf application/pdf %PDF-1.7 facture");
        assertThat(this.envois.getFirst().filNonBloquant())
                .as("envoi SMTP sur le fil non bloquant « %s »", this.envois.getFirst().fil())
                .isFalse();
        assertThat(this.envois.getFirst().fil()).startsWith("boundedElastic-");
    }
}

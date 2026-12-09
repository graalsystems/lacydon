package graal.systems.notification.api;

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

import tools.jackson.databind.ObjectMapper;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.notification.Message;
import graal.systems.notification.port.MessageManagerInputPort;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpStatus;
import org.springframework.http.codec.multipart.Part;
import org.springframework.stereotype.Component;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.util.Optional;

@Slf4j
@Component
@RequiredArgsConstructor(onConstructor = @__(@Autowired))
public class MessageHandler {

    private final TenantWebArgumentResolver tenantWebArgumentResolver;
    private final MessageManagerInputPort messageManagerInputPort;
    private final ObjectMapper objectMapper;
    private final graal.systems.security.rbac.RbacService rbacService;

    /**
     * Balayage des écritures (2026-10-03) : tout utilisateur du locataire envoyait des messages (courriel,
     * Teams) à des destinataires de son choix. Réservé à l'administrateur de la plateforme ; les envois de
     * graal passent par NotificationBridges (InternalCall) ou par le domaine, pas par cette route.
     */
    public Mono<ServerResponse> send(ServerRequest request) {
        return this.rbacService.isPlatformAdministrator()
                .flatMap(admin -> admin ? Mono.<Void>empty()
                        : Mono.error(graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("/message/send")))
                .then(this.tenantWebArgumentResolver.getTenant(request))
                .flatMap(tenant -> {

                    return request.multipartData()
                            .map(MultiValueMap::toSingleValueMap)
                            .flatMap(parts -> {

                                Mono<Message> messageMono = parts.get("message").content()
                                        .reduce(DataBuffer::write)
                                        .map(DataBuffer::asInputStream)
                                        // S1 : Jackson 3 ne leve plus d'IOException verifiee ;
                                        // le catch devenait une erreur de compilation. On garde le
                                        // report d'erreur sur le sink pour les exceptions Jackson,
                                        // qui sont desormais non verifiees.
                                        .handle((stream, sink) -> {
                                            try {
                                                sink.next(this.objectMapper.readValue(stream, Message.class));
                                            } catch (tools.jackson.core.JacksonException e) {
                                                // La partie « message » du client est illisible : 400 MALFORMED_BODY, pas 500.
                                                sink.error(new org.springframework.core.codec.DecodingException("JSON decoding error", e));
                                            } catch (RuntimeException e) {
                                                sink.error(e);
                                            }
                                        });

                                Part attachmentPart = parts.get("attachment");
                                Mono<Optional<Blob>> attachmentMono = Mono.just(Optional.empty());
                                if (attachmentPart != null) {
                                    ByteBufferBlob blob = new ByteBufferBlob();
                                    blob.setData(attachmentPart.content());
                                    BlobMetadata blobMetadata = new BlobMetadata();
                                    blobMetadata.setFilename(attachmentPart.headers().getContentDisposition().getFilename());
                                    blobMetadata.setSize(attachmentPart.headers().getContentLength());
                                    blobMetadata.setContentType(attachmentPart.headers().getContentType());
                                    blob.setMetadata(blobMetadata);
                                    attachmentMono = Mono.just(Optional.of(blob));
                                }

                                return Mono.zip(messageMono, attachmentMono)
                                        .flatMap(zip -> {
                                            Message message = zip.getT1();
                                            Optional<Blob> attachment = zip.getT2();
                                            return this.messageManagerInputPort.sendMessage(tenant, message, attachment)
                                                    .flatMap(m -> ServerResponse.status(HttpStatus.CREATED)
                                                            .bodyValue(m));
                                        });
                            });

//                    Flux<Part> body = request.body(BodyExtractors.toParts());
//
//                    Mono<Message> messageMono = body.filter(part -> "message".equals(part.name())).last()
//                            .flatMap(part -> part.content()
//                                    .reduce(DataBuffer::write)
//                                    .map(DataBuffer::asInputStream)
//                                    .handle((stream, sink) -> {
//                                        try {
//                                            sink.next(this.objectMapper.readValue(stream, Message.class));
//                                        } catch (IOException e) {
//                                            sink.error(e);
//                                        }
//                                    }));
//
//                    Mono<Optional<Blob>> attachmentMono = body.filter(part -> "attachment".equals(part.name())).last()
//                            .map(part -> {
//                                ByteBufferBlob blob = new ByteBufferBlob();
//                                blob.setData(part.content());
//                                BlobMetadata blobMetadata = new BlobMetadata();
//                                blobMetadata.setFilename(part.headers().getContentDisposition().getFilename());
//                                blobMetadata.setSize(part.headers().getContentLength());
//                                blobMetadata.setContentType(part.headers().getContentType());
//                                blob.setMetadata(blobMetadata);
//                                return Optional.of(blob);
//                            })
//                            .switchIfEmpty(Mono.just(Optional.empty()));
//
//                    return Mono.zip(messageMono, attachmentMono)
//                            .flatMap(zip -> {
//                                Message message = zip.getT1();
//                                Optional<Blob> attachment = zip.getT2();
//                                return this.messageManagerInputPort.sendMessage(tenant, message, attachment)
//                                        .flatMap(m -> ServerResponse.status(HttpStatus.CREATED)
//                                                .bodyValue(m));
//                            });
                });
    }

    //    private final TenantWebArgumentResolver tenantWebArgumentResolver;
//    private final MessageManagerInputPort messageManagerInputPort;
//
//    public Mono<ServerResponse> send(ServerRequest request) {
//        return this.tenantWebArgumentResolver.getTenant(request)
//                .flatMap(tenant ->
//                        request.bodyToMono(Message.class)
//                                .flatMap(message -> this.messageManagerInputPort.sendMessage(tenant, message, Optional.empty()))
//                                .flatMap(m -> ServerResponse.status(HttpStatus.CREATED)
//                                        .bodyValue(m))
//                );
//    }
}

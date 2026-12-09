package graal.systems.code.api;
//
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

import graal.systems.code.ApiConfiguration;
import graal.systems.core.Blob;
import graal.systems.core.BlobMetadata;
import graal.systems.core.ByteBufferBlob;
import graal.systems.core.Tenant;
import graal.systems.rest.SharedRestConstants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.reactive.function.BodyInserters;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
@AutoConfigureWebTestClient(timeout = "PT10S")
public class CodeHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.codeManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.codeManagerInputPort);
    }

    @Test
    @DisplayName("Download code")
    public void downloadCode() {

        // Given
        DefaultDataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;
        ByteBufferBlob blob = new ByteBufferBlob();
        DataBuffer buffer = factory.wrap(ByteBuffer.wrap("some code".getBytes(StandardCharsets.UTF_8)));
        blob.setData(Flux.just(buffer));
        BlobMetadata metadata = new BlobMetadata();
        metadata.setSize(9L); // "some code"
        metadata.setFilename("Main.java");
        metadata.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        blob.setMetadata(metadata);
        when(this.codeManagerInputPort.downloadCode(Mockito.any(), eq("sas"), eq("beam"), any(Flux.class))).thenReturn(Mono.just(blob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/code?download&source=sas&destination=beam")
                // Le contrat : corps multipart, le code source en partie fichier (fix/lowcode-definition).
                .body(BodyInserters.fromMultipartData(source()))
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .expectBody(String.class).isEqualTo("some code");

        Mockito.verify(this.codeManagerInputPort).downloadCode(Mockito.any(), eq("sas"), eq("beam"), any(Flux.class));
    }

    @Test
    @DisplayName("Verify code")
    public void verifyCode() {

        // Given
        when(this.codeManagerInputPort.verifyCode(Mockito.any(), eq("sas"), eq("beam"), any(Flux.class))).thenReturn(Mono.just(true));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .post()
                .uri(getBase() + "/code?verify&source=sas&destination=beam")
                .bodyValue("""
                        i'm a teacup
                        """)
                .exchange();

        // Then
        actions
                .expectStatus().isOk();

        Mockito.verify(this.codeManagerInputPort).verifyCode(Mockito.any(), eq("sas"), eq("beam"), any(Flux.class));
    }

    private String getBase() {
        return SharedRestConstants.V1;
    }

    private static org.springframework.util.MultiValueMap<String, org.springframework.http.HttpEntity<?>> source() {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", new ByteArrayResource("i'm a teacup".getBytes(StandardCharsets.UTF_8)) {
            @Override
            public String getFilename() {
                return "Main.sas";
            }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        return builder.build();
    }
}

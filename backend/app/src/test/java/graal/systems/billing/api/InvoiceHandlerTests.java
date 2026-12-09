package graal.systems.billing.api;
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

import graal.systems.billing.ApiConfiguration;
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

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
@AutoConfigureWebTestClient(timeout = "10000")
public class InvoiceHandlerTests extends BaseHandlerTests {

    @Autowired
    private WebTestClient webTestClient;

    @LocalServerPort
    private int port;

    private Tenant tenant;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.invoiceManagerInputPort);
        this.tenant = new Tenant();
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
    }

    @AfterEach
    public void after() {
        Mockito.verify(this.tenantWebArgumentResolver).getTenant(Mockito.any());
        Mockito.verifyNoMoreInteractions(this.tenantWebArgumentResolver, this.invoiceManagerInputPort);
    }

    @Test
    @DisplayName("Download invoice")
    public void downloadInvoice() {

        // Given
        DefaultDataBufferFactory factory = DefaultDataBufferFactory.sharedInstance;
        ByteBufferBlob blob = new ByteBufferBlob();
        DataBuffer buffer = factory.wrap(ByteBuffer.wrap("some invoice".getBytes(StandardCharsets.UTF_8)));
        blob.setData(Flux.just(buffer));
        BlobMetadata metadata = new BlobMetadata();
        // S2 : le corps fait 12 octets ("some invoice"), pas 15. Le handler pose
        // Content-Length depuis cette métadonnée : avec 15, le serveur annonce trois octets qu'il
        // n'enverra jamais et le client attend indéfiniment — le test finissait en
        // « Timeout on blocking read for 10000000000 NANOSECONDS ». La pile HTTP de Boot 2.6
        // fermait la réponse malgré l'écart, celle de Boot 4 ne le fait plus. C'est la fixture qui
        // était fausse, pas le handler.
        metadata.setSize((long) "some invoice".getBytes(StandardCharsets.UTF_8).length);
        metadata.setFilename("invoice.pdf");
        metadata.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        blob.setMetadata(metadata);

        when(this.invoiceManagerInputPort.downloadInvoiceById(this.tenant, "id-1")).thenReturn(Mono.just(blob));

        // When
        WebTestClient.ResponseSpec actions = this.webTestClient
                .get()
                .uri(getBase() + "/invoices/id-1?download")
                .exchange();

        // Then
        actions
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .expectBody()
                .consumeWith(response -> {
                    assertThat(response.getResponseBody()).
                            isNotNull()
                            .isEqualTo("some invoice".getBytes(StandardCharsets.UTF_8));
                });

        Mockito.verify(this.invoiceManagerInputPort).downloadInvoiceById(this.tenant, "id-1");
    }

    private String getBase() {
        return SharedRestConstants.V1;
    }
}

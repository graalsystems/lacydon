package graal.systems.system.api.data;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.DataManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

/**
 * {@code POST /data} et {@code DELETE /data} sur la VRAIE route ({@code DataRestApiConfig#dataRouterFunction})
 * et le vrai handler : les deux ports rendent un {@code Mono<Void>}. Avec {@code .flatMap(m -> ServerResponse…)},
 * le flatMap ne s'exécutait jamais et un dépôt (une suppression) réussi répondait 200 sans corps ; le contrat
 * dit 201 ({@code uploadTenantDataFile}) et 202 ({@code deleteTenantDataFiles}). Défaut du 2026-10-25.
 */
class DataHandlerMonoVoidTest {

    private final TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
    private final DataManagerInputPort data = Mockito.mock(DataManagerInputPort.class);
    private WebTestClient client;

    @BeforeEach
    void before() {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Mockito.when(this.tenants.getTenant(ArgumentMatchers.any())).thenReturn(Mono.just(tenant));
        this.client = WebTestClient.bindToRouterFunction(
                new DataRestApiConfig(JsonMapper.builder().build()).dataRouterFunction(new DataHandler(this.tenants, this.data))).build();
    }

    @Test
    @DisplayName("POST /data réussi : 201, plus un 200 vide")
    void uploadingAFileAnswers201() {
        Mockito.when(this.data.uploadFile(ArgumentMatchers.any(), ArgumentMatchers.eq("/raw"), ArgumentMatchers.any())).thenReturn(Mono.empty());
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("filename", new ByteArrayResource(new byte[]{1, 2, 3}) {
            @Override
            public String getFilename() {
                return "a.csv";
            }
        });

        this.client.post().uri("/api/v1/data?path=/raw").header("X-Tenant", "energie-demo")
                .accept(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isCreated();
        Mockito.verify(this.data).uploadFile(ArgumentMatchers.any(), ArgumentMatchers.eq("/raw"), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("DELETE /data réussi : 202, plus un 200 vide")
    void deletingFilesAnswers202() {
        Mockito.when(this.data.deleteFiles(ArgumentMatchers.any(), ArgumentMatchers.eq(List.of("a.csv", "b.csv")))).thenReturn(Mono.empty());

        this.client.delete().uri("/api/v1/data?path=a.csv&path=b.csv").header("X-Tenant", "energie-demo").exchange()
                .expectStatus().isAccepted();
        Mockito.verify(this.data).deleteFiles(ArgumentMatchers.any(), ArgumentMatchers.eq(List.of("a.csv", "b.csv")));
    }
}

// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.api;

import graal.systems.core.Tenant;
import graal.systems.system.ApiConfiguration;
import graal.systems.system.Bucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

/**
 * 2026-10-25 (dev) : déposer ou supprimer un fichier dans un bucket répondait 404 BUCKET_NOT_FOUND
 * alors que l'écriture avait réussi — `uploadFile` et `deleteFiles` rendent un Mono&lt;Void&gt;, le
 * `flatMap` qui devait produire la réponse ne s'exécutait jamais et le `switchIfEmpty` prenait la main.
 */
@AutoConfigureWebTestClient
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = {RestApiConfig.class, ApiConfiguration.class})
public class BucketHandlerTests extends BaseHanderTests {

    @Autowired
    private WebTestClient webTestClient;

    private Tenant tenant;
    private Bucket bucket;

    @BeforeEach
    public void before() {
        Mockito.reset(this.tenantWebArgumentResolver, this.bucketManagerInputPort);
        this.tenant = new Tenant();
        this.bucket = new Bucket();
        this.bucket.setId("b1");
        Mockito.when(this.tenantWebArgumentResolver.getTenant(Mockito.any())).thenReturn(Mono.just(this.tenant));
    }

    @Test
    @DisplayName("déposer un fichier dans un bucket existant : 201, pas 404")
    public void uploadIs201() {
        Mockito.when(this.bucketManagerInputPort.findBucketByBucketId(this.tenant, "b1")).thenReturn(Mono.just(this.bucket));
        Mockito.when(this.bucketManagerInputPort.uploadFile(ArgumentMatchers.eq(this.tenant), ArgumentMatchers.eq(this.bucket),
                ArgumentMatchers.eq("archives/"), ArgumentMatchers.<Flux<graal.systems.core.Blob>>any()))
                .thenAnswer(inv -> inv.<Flux<?>>getArgument(3).then());
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", new ByteArrayResource(new byte[0]) {
            @Override
            public String getFilename() {
                return "keep";
            }
        });

        this.webTestClient.post()
                .uri(Constants.V1 + "/buckets/b1/data?path=archives/")
                .accept(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isCreated();
    }

    @Test
    @DisplayName("déposer dans un bucket inconnu : 404 BUCKET_NOT_FOUND")
    public void uploadUnknownBucketIs404() {
        Mockito.when(this.bucketManagerInputPort.findBucketByBucketId(this.tenant, "b1")).thenReturn(Mono.empty());
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("file", "x");

        this.webTestClient.post()
                .uri(Constants.V1 + "/buckets/b1/data?path=archives/")
                .accept(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange()
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("BUCKET_NOT_FOUND");
    }

    @Test
    @DisplayName("supprimer des fichiers d'un bucket existant : 202, pas 404")
    public void deleteFilesIs202() {
        Mockito.when(this.bucketManagerInputPort.findBucketByBucketId(this.tenant, "b1")).thenReturn(Mono.just(this.bucket));
        Mockito.when(this.bucketManagerInputPort.deleteFiles(this.tenant, this.bucket, List.of("archives/keep"))).thenReturn(Mono.empty());

        this.webTestClient.delete()
                .uri(Constants.V1 + "/buckets/b1/data?path=archives/keep")
                .exchange()
                .expectStatus().isAccepted();
        Mockito.verify(this.bucketManagerInputPort).deleteFiles(this.tenant, this.bucket, List.of("archives/keep"));
    }
}

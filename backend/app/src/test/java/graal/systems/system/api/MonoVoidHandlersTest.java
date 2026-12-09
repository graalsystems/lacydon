package graal.systems.system.api;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Project;
import graal.systems.system.api.common.TenantWebArgumentResolver;
import graal.systems.system.port.HistoryManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.MetricManagerInputPort;
import graal.systems.system.port.ProjectManagerInputPort;
import graal.systems.system.port.WorkflowManagerInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.mock.web.reactive.function.server.MockServerRequest;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.server.RouterFunction;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le défaut du 2026-10-25 : {@code portQuiRendMonoVoid(...).flatMap(m -> ServerResponse...)} ne répond
 * jamais — un {@code Mono<Void>} n'émet aucune valeur, le {@code flatMap} ne s'exécute pas. Selon l'aval,
 * le client reçoit un 200 sans corps (le handler rend un Mono vide) ou l'erreur d'un {@code switchIfEmpty}
 * (404 à une écriture réussie). Ces tests passent par la VRAIE route
 * ({@code RestApiConfig#systemApiRouterFunction}) et les vrais handlers, les ports en doublons Mockito :
 * ils échouent sur le {@code flatMap}, passent sur le {@code then}.
 */
class MonoVoidHandlersTest {

    private final TenantWebArgumentResolver tenants = Mockito.mock(TenantWebArgumentResolver.class);
    private final LibraryManagerInputPort libraries = Mockito.mock(LibraryManagerInputPort.class);
    private final HistoryManagerInputPort histories = Mockito.mock(HistoryManagerInputPort.class);
    private final ProjectManagerInputPort projects = Mockito.mock(ProjectManagerInputPort.class);
    private HistoryHandler historyHandler;
    private WebTestClient client;

    @BeforeEach
    void before() throws Exception {
        Tenant tenant = new Tenant();
        tenant.setId("energie-demo");
        Mockito.when(this.tenants.getTenant(ArgumentMatchers.any())).thenReturn(Mono.just(tenant));

        LibraryHandler libraryHandler = new LibraryHandler(this.libraries, this.tenants);
        this.historyHandler = new HistoryHandler(this.histories, this.tenants);
        ProjectHandler projectHandler = new ProjectHandler(Mockito.mock(WorkflowManagerInputPort.class), this.projects,
                Mockito.mock(JobManagerInputPort.class), this.tenants, Mockito.mock(MetricManagerInputPort.class),
                Mockito.mock(InstantFactory.class), JsonMapper.builder().build(),
                Mockito.mock(graal.systems.system.port.IdempotentCreationInputPort.class));

        // La vraie table de routage : les trois handlers éprouvés sont réels, les autres des doublons.
        Method factory = Arrays.stream(RestApiConfig.class.getMethods())
                .filter(m -> m.getName().equals("systemApiRouterFunction"))
                .findFirst().orElseThrow();
        Object[] handlers = new Object[factory.getParameterCount()];
        Parameter[] parameters = factory.getParameters();
        for (int i = 0; i < parameters.length; i++) {
            Class<?> type = parameters[i].getType();
            handlers[i] = type == LibraryHandler.class ? libraryHandler
                    : type == HistoryHandler.class ? this.historyHandler
                    : type == ProjectHandler.class ? projectHandler
                    : Mockito.mock(type);
        }
        RouterFunction<?> routes = (RouterFunction<?>) factory.invoke(new RestApiConfig(JsonMapper.builder().build()), handlers);
        this.client = WebTestClient.bindToRouterFunction(routes).build();
    }

    @Test
    @DisplayName("DELETE /libraries/{id} réussi : 202, plus un 200 vide")
    void deletingALibraryAnswers202() {
        Mockito.when(this.libraries.deleteLibraryById(ArgumentMatchers.any(), ArgumentMatchers.eq("lib-1"))).thenReturn(Mono.empty());

        this.client.delete().uri("/api/v1/libraries/lib-1").header("X-Tenant", "energie-demo").exchange()
                .expectStatus().isAccepted();
        Mockito.verify(this.libraries).deleteLibraryById(ArgumentMatchers.any(), ArgumentMatchers.eq("lib-1"));
    }

    @Test
    @DisplayName("POST /history : le handler rend une réponse 200 (il rendait un Mono vide)")
    void addingAResourceHistoryAnswers200() {
        Mockito.when(this.histories.addResourceHistoryForUser(ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.empty());

        // Par HTTP, un Mono vide et un 200 sans corps se ressemblent : la preuve est la réponse ÉMISE.
        MockServerRequest request = MockServerRequest.builder()
                .queryParam("id", "job-1").queryParam("type", "job").header("X-Tenant", "energie-demo").build();
        StepVerifier.create(this.historyHandler.addResourceHistoryForUser(request))
                .assertNext(response -> assertThat(response.statusCode()).isEqualTo(HttpStatus.OK))
                .verifyComplete();

        this.client.post().uri("/api/v1/history?id=job-1&type=job").header("X-Tenant", "energie-demo").exchange()
                .expectStatus().isOk().expectBody().isEmpty();
    }

    @Test
    @DisplayName("POST /projects/{id}/banner réussi : 201 (contrat uploadBanner), plus un 404 PROJECT_NOT_FOUND")
    void uploadingABannerAnswers201() {
        Project project = new Project();
        project.setId("prj-1");
        Mockito.when(this.projects.findProjectById(ArgumentMatchers.any(), ArgumentMatchers.eq("prj-1"))).thenReturn(Mono.just(project));
        Mockito.when(this.projects.updateBanner(ArgumentMatchers.any(), ArgumentMatchers.eq(project), ArgumentMatchers.any())).thenReturn(Mono.empty());

        banner("prj-1").expectStatus().isCreated();
        Mockito.verify(this.projects).updateBanner(ArgumentMatchers.any(), ArgumentMatchers.eq(project), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("POST /projects/{id}/banner sur un projet introuvable : toujours 404 PROJECT_NOT_FOUND")
    void aBannerForAnUnknownProjectIsStill404() {
        Mockito.when(this.projects.findProjectById(ArgumentMatchers.any(), ArgumentMatchers.eq("inconnu"))).thenReturn(Mono.empty());

        banner("inconnu").expectStatus().isNotFound()
                .expectBody(String.class).value(body -> assertThat(body).contains("PROJECT_NOT_FOUND"));
        Mockito.verify(this.projects, Mockito.never()).updateBanner(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    private WebTestClient.ResponseSpec banner(String projectId) {
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("filename", new ByteArrayResource(new byte[]{1, 2, 3}) {
            @Override
            public String getFilename() {
                return "banner.png";
            }
        });
        return this.client.post().uri("/api/v1/projects/" + projectId + "/banner").header("X-Tenant", "energie-demo")
                .body(BodyInserters.fromMultipartData(body.build()))
                .exchange();
    }
}

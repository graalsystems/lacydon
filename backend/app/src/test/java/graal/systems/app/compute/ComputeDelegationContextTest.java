package graal.systems.app.compute;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.app.context.FullContext;
import graal.systems.app.context.FullContextTest;
import graal.systems.core.Tenant;
import graal.systems.system.IdempotentCreation.Outcome;
import graal.systems.system.port.IdempotentCreationInputPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le calcul delegue par un agent, sur le VRAI {@code graal-api} et une VRAIE PostgreSQL : migrations
 * (colonnes {@code external_ref}, table {@code idempotency_key}), {@code Idempotency-Key} sur la creation
 * d'un job de bout en bout, concurrence sur la meme cle, et {@code external_ref} dans le journal d'audit.
 *
 * <p>Limite assumee : ce harnais n'a pas d'ordonnanceur, un lancement de run reel n'y aboutit pas ; la
 * relecture d'un run par {@code external_ref} est couverte par les tests unitaires de gestionnaire.</p>
 */
class ComputeDelegationContextTest extends FullContextTest {

    static final MediaType JOB = MediaType.parseMediaType("application/vnd.graal.systems.v1.job+json");
    static final MediaType JOBRUN = MediaType.parseMediaType("application/vnd.graal.systems.v1.jobrun+json");

    @Autowired
    IdempotentCreationInputPort idempotentCreation;

    @BeforeEach
    void seed() {
        FullContext.seedTwoTenants();
    }

    @Test
    @DisplayName("les migrations posent external_ref (run, audit) et la table idempotency_key")
    void migrationsApplied() {
        assertThat(FullContext.queryString("select count(*)::text from information_schema.columns where table_schema = 's_system' "
                + "and table_name = 'run' and column_name = 'external_ref'")).isEqualTo("1");
        assertThat(FullContext.queryString("select count(*)::text from information_schema.columns where table_schema = 's_iam' "
                + "and table_name = 'audit_action' and column_name = 'external_ref'")).isEqualTo("1");
        assertThat(FullContext.queryString("select count(*)::text from information_schema.tables where table_name = 'idempotency_key'"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("createJobForProject : meme cle = meme job (200 + Idempotent-Replayed), autre contenu = 409, cle invalide = 400")
    void jobCreationIsIdempotent() {
        String name = "idem-" + UUID.randomUUID();
        String key = "k-" + UUID.randomUUID();
        Map<String, Object> body = Map.of("name", name, "identity_id", FullContext.IDENTITY_A,
                "options", Map.of("type", "bash", "lines", List.of("echo bonjour"), "instance_type", "Standard_Development_D1_v1"));

        EntityExchangeResult<String> first = post(key, body);
        assertThat(first.getStatus().value()).as("reponse : %s", first.getResponseBody()).isIn(200, 201);
        assertThat(first.getResponseHeaders().getFirst("Idempotent-Replayed")).isNull();
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + name + "'")).isEqualTo("1");

        EntityExchangeResult<String> replay = post(key, body);
        assertThat(replay.getStatus().value()).as("reponse : %s", replay.getResponseBody()).isEqualTo(200);
        assertThat(replay.getResponseHeaders().getFirst("Idempotent-Replayed")).isEqualTo("true");
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + name + "'")).isEqualTo("1");
        String id = FullContext.queryString("select id from s_system.job where name = '" + name + "'");
        assertThat(replay.getResponseBody()).contains(id);

        EntityExchangeResult<String> reused = post(key, Map.of("name", name + "-autre", "identity_id", FullContext.IDENTITY_A,
                "options", Map.of("type", "bash", "lines", List.of("echo bonjour"), "instance_type", "Standard_Development_D1_v1")));
        assertThat(reused.getStatus().value()).as("reponse : %s", reused.getResponseBody()).isEqualTo(409);
        assertThat(reused.getResponseBody()).contains("IDEMPOTENCY_KEY_REUSED");
        assertThat(FullContext.queryString("select count(*)::text from s_system.job where name = '" + name + "-autre'")).isEqualTo("0");

        EntityExchangeResult<String> invalid = post("cle avec espace", body);
        assertThat(invalid.getStatus().value()).isEqualTo(400);
        assertThat(invalid.getResponseBody()).contains("INVALID_IDEMPOTENCY_KEY");
    }

    @Test
    @DisplayName("seize requetes concurrentes sur la meme cle : une seule creation, les autres rendent la meme ressource")
    void concurrentClaimsCreateOnce() {
        Tenant tenant = tenantA();
        String key = "conc-" + UUID.randomUUID();
        AtomicInteger created = new AtomicInteger();
        List<Outcome<String>> outcomes = Flux.range(0, 16)
                .flatMap(i -> this.idempotentCreation.<String>execute(tenant, "principal-conc", "createRunForJob", key, "empreinte",
                        id -> Mono.fromSupplier(() -> {
                            created.incrementAndGet();
                            return id;
                        }),
                        Mono::just).subscribeOn(Schedulers.parallel()), 16)
                .collectList().block();
        assertThat(created.get()).isEqualTo(1);
        assertThat(outcomes).hasSize(16);
        long createdOutcomes = outcomes.stream().filter(o -> o instanceof Outcome.Created).count();
        assertThat(createdOutcomes).isEqualTo(1);
        assertThat(outcomes.stream().filter(o -> o instanceof Outcome.Replayed || o instanceof Outcome.InProgress).count()).isEqualTo(15);
        assertThat(FullContext.queryString("select count(*)::text from s_system.idempotency_key where idempotency_key = '" + key + "'"))
                .isEqualTo("1");
    }

    @Test
    @DisplayName("external_ref : inscrit dans le journal d'audit meme si le lancement echoue, filtrable et exporte, 400 s'il est trop long")
    void externalRefIsAudited() {
        String ref = "ref-" + UUID.randomUUID();
        EntityExchangeResult<String> launch = this.client.post().uri("/api/v1/jobs/job-inexistant/runs")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .contentType(JOBRUN).accept(MediaType.ALL)
                .bodyValue(Map.of("name", "audit", "external_ref", ref))
                .exchange().expectBody(String.class).returnResult();
        // Le job n'existe pas : le lancement echoue, la trace de la reference demeure.
        assertThat(launch.getStatus().is2xxSuccessful()).as("reponse : %s", launch.getResponseBody()).isFalse();
        assertThat(FullContext.queryString("select count(*)::text from s_iam.audit_action where external_ref = '" + ref + "'"))
                .isEqualTo("1");

        EntityExchangeResult<String> filtered = this.client.get().uri("/api/v1/audit/actions?external_ref=" + ref)
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .accept(MediaType.ALL)
                .exchange().expectBody(String.class).returnResult();
        assertThat(filtered.getStatus().value()).as("reponse : %s", filtered.getResponseBody()).isEqualTo(200);
        assertThat(filtered.getResponseBody()).contains(ref).contains("\"external_ref\"");

        EntityExchangeResult<String> tooLong = this.client.post().uri("/api/v1/jobs/job-inexistant/runs")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .contentType(JOBRUN).accept(MediaType.ALL)
                .bodyValue(Map.of("name", "audit", "external_ref", "x".repeat(257)))
                .exchange().expectBody(String.class).returnResult();
        assertThat(tooLong.getStatus().value()).isEqualTo(400);
        assertThat(tooLong.getResponseBody()).contains("EXTERNAL_REF_INVALID");
    }

    private static Tenant tenantA() {
        Tenant tenant = new Tenant();
        tenant.setId(FullContext.TENANT_A);
        tenant.setRealm(FullContext.REALM_A);
        return tenant;
    }

    private EntityExchangeResult<String> post(String key, Map<String, Object> body) {
        return this.client.post().uri("/api/v1/projects/c7-projet-a/jobs")
                .header("Authorization", "Bearer " + FullContext.userToken(FullContext.REALM_A, "sub-a"))
                .header("X-Tenant", FullContext.TENANT_A)
                .header("Idempotency-Key", key)
                .contentType(JOB)
                .accept(MediaType.ALL)
                .bodyValue(body)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }
}

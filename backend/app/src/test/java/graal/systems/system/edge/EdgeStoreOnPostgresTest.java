package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.system.Event;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.PagedLogs;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * La boîte d'envoi, l'idempotence, les journaux, les codes et l'état désiré sur un VRAI PostgreSQL (le
 * changelog {@code s_system} joué tel qu'en production), deux {@link EdgeStore} sur deux pools comme
 * deux répliques. PostgreSQL : Testcontainers sur le poste, le sidecar de la CI ({@code GRAAL_TEST_POSTGRES_URL}).
 * Aucun broker : la publication passe par un faux transport qui compte.
 */
class EdgeStoreOnPostgresTest {

    static final Instant T0 = Instant.parse("2026-10-19T10:00:00Z");
    static final String TENANT = "edge-t";

    static ReplicaTestDatabase db;
    static EdgeStore a;
    static EdgeStore b;
    static final AtomicReference<Instant> clock = new AtomicReference<>(T0);
    static final EdgeKeys keys = EdgeKeys.of(EdgeTestKeys.p256().getPrivate());

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("edge_store");
        db.migrate("s_system", "classpath:/db/changelog/db.changelog-job-master.xml");
        a = new EdgeStore(db.newDatabaseClient());
        b = new EdgeStore(db.newDatabaseClient());
    }

    static String device() throws Exception {
        String id = UUID.randomUUID().toString();
        db.execute("insert into s_system.device (id, tenant_id, name, description, created, updated, labels, public_key, target) values "
                + "('" + id + "', '" + TENANT + "', 'site', 'site de test', now(), now(), '{}', 'cle', '{\"type\":\"kubernetes\",\"mode\":\"agent\"}')");
        return id;
    }

    static String run(String deviceId, String status) throws Exception {
        String job = "edge-job-" + UUID.randomUUID();
        String run = "edge-run-" + UUID.randomUUID();
        db.execute("insert into s_system.job(id, identity_id, scope, tenant_id, project_id, created, description, max_retries, metadata, labels, "
                + "name, notifications, libraries, secrets, options, parameters, schedule, timeout_seconds, updated, owner, is_continuous) values "
                + "('" + job + "', null, 'user', '" + TENANT + "', 'edge-projet', now(), 'edge', 0, '{}', '{}', "
                + "'" + job + "', '{}', '[]', '[]', '{\"type\":\"bash\"}', '[]', null, 0, now(), 'u', false)");
        db.execute("insert into s_system.run(id, tenant_id, project_id, job_id, infrastructure_id, device_id, created, description, "
                + "is_continuous, metadata, name, owner, status, parameters, updated) values "
                + "('" + run + "', '" + TENANT + "', 'edge-projet', '" + job + "', null, '" + deviceId + "', now(), 'edge', false, '{}', 'edge', 'u', '"
                + status + "', '[]', now())");
        return run;
    }

    static EdgeStore.Outgoing message(String deviceId, String runId, Instant notAfter) {
        String id = UUID.randomUUID().toString();
        byte[] payload = EdgeMessages.run(id, TENANT, deviceId, clock.get(), notAfter == null ? clock.get().plusSeconds(3600) : notAfter,
                runId, "job", "projet", Map.of("type", "bash"));
        return new EdgeStore.Outgoing(id, TENANT, deviceId, "run", runId, "job", new String(payload, StandardCharsets.UTF_8), notAfter, 0, clock.get());
    }

    /** Un transport qui compte les publications par message ; panne simulée à la demande. */
    static final class CountingTransport implements EdgeTransport {
        final Map<String, Integer> published = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<String> keys = new ConcurrentLinkedQueue<>();
        final AtomicBoolean down = new AtomicBoolean();

        @Override
        public void publish(String routingKey, String messageId, byte[] body, Long expirationMs) {
            if (this.down.get()) {
                throw new IllegalStateException("broker absent");
            }
            EdgeEnvelope.parse(body);
            this.keys.add(routingKey);
            this.published.merge(messageId, 1, Integer::sum);
        }
    }

    static EdgePublisher publisher(EdgeStore store, EdgeTransport transport, EdgeRunEvents runs) {
        return new EdgePublisher(store, keys, transport, EdgeSettings.defaults(), runs, clock::get);
    }

    @Test
    @DisplayName("boîte d'envoi : 40 commandes, deux répliques qui publient en même temps → chacune publiée UNE fois")
    void eachCommandIsPublishedOnceByTwoReplicas() throws Exception {
        String d1 = device();
        String d2 = device();
        List<String> ids = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            EdgeStore.Outgoing m = message(i % 2 == 0 ? d1 : d2, "r" + i, null);
            ids.add(m.id());
            a.enqueue(m, clock.get(), clock.get()).block();
        }
        CountingTransport transport = new CountingTransport();
        EdgePublisher pa = publisher(a, transport, Mockito.mock(EdgeRunEvents.class));
        EdgePublisher pb = publisher(b, transport, Mockito.mock(EdgeRunEvents.class));

        for (int round = 0; round < 10 && !transport.published.keySet().containsAll(ids); round++) {
            Flux.range(0, 6).flatMap(i -> (i % 2 == 0 ? pa : pb).publishOnce().subscribeOn(Schedulers.boundedElastic()))
                    .collectList().block(Duration.ofSeconds(60));
        }

        // La base est partagée par les tests de la classe : on ne compte que CES commandes.
        assertThat(transport.published.keySet()).containsAll(ids);
        assertThat(ids).as("aucune commande publiée deux fois").allMatch(id -> transport.published.get(id) == 1);
        assertThat(transport.keys).contains("graal.v1." + TENANT + "." + d1 + ".cmd", "graal.v1." + TENANT + "." + d2 + ".cmd");
        for (String id : ids) {
            assertThat(a.state(id).block()).isEqualTo("sent");
        }
    }

    @Test
    @DisplayName("retenue : une commande dont le run n'est pas encore écrit ne part pas ; release la libère")
    void heldUntilReleased() throws Exception {
        String d = device();
        EdgeStore.Outgoing m = message(d, "run-held-" + UUID.randomUUID(), null);
        a.enqueue(m, clock.get().plusSeconds(30), clock.get()).block();
        CountingTransport transport = new CountingTransport();
        EdgePublisher p = publisher(a, transport, Mockito.mock(EdgeRunEvents.class));

        p.publishOnce().block();
        assertThat(transport.published).doesNotContainKey(m.id());

        assertThat(a.release(TENANT, m.runId(), clock.get()).block()).isEqualTo(1L);
        p.publishOnce().block();
        assertThat(transport.published).containsEntry(m.id(), 1);
    }

    @Test
    @DisplayName("broker absent : la commande reste en file, et part au retour du broker")
    void brokerDownThenBack() throws Exception {
        String d = device();
        EdgeStore.Outgoing m = message(d, "run-down-" + UUID.randomUUID(), null);
        a.enqueue(m, clock.get(), clock.get()).block();
        CountingTransport transport = new CountingTransport();
        transport.down.set(true);
        EdgePublisher p = publisher(a, transport, Mockito.mock(EdgeRunEvents.class));

        p.publishOnce().block();
        assertThat(a.state(m.id()).block()).isEqualTo("queued");

        transport.down.set(false);
        clock.set(T0.plusSeconds(120));
        try {
            p.publishOnce().block();
        } finally {
            clock.set(T0);
        }
        assertThat(transport.published).containsEntry(m.id(), 1);
        assertThat(a.state(m.id()).block()).isEqualTo("sent");
    }

    @Test
    @DisplayName("not_after dépassé sans acquittement : run failed RUN_EXPIRED, UNE fois, même à deux répliques ; jamais publié")
    void expiredRunsFailOnce() throws Exception {
        String d = device();
        String runId = run(d, "pending");
        EdgeStore.Outgoing m = message(d, runId, T0.minusSeconds(600));
        a.enqueue(m, T0.minusSeconds(3600), T0.minusSeconds(3600)).block();
        EdgeRunEvents runs = Mockito.mock(EdgeRunEvents.class);
        Mockito.when(runs.fail(ArgumentMatchers.anyString(), ArgumentMatchers.anyString(), ArgumentMatchers.any(), ArgumentMatchers.anyString(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Mono.just(new Event()));
        CountingTransport transport = new CountingTransport();

        Flux.range(0, 4).flatMap(i -> publisher(i % 2 == 0 ? a : b, transport, runs).tick().subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(60));

        assertThat(transport.published).doesNotContainKey(m.id());
        assertThat(a.state(m.id()).block()).isEqualTo("expired");
        Mockito.verify(runs, Mockito.times(1)).fail(ArgumentMatchers.eq(TENANT), ArgumentMatchers.eq(d),
                ArgumentMatchers.argThat(r -> r.runId().equals(runId) && r.deviceId().equals(d)),
                ArgumentMatchers.eq(EdgeRunEvents.RUN_EXPIRED), ArgumentMatchers.any(), ArgumentMatchers.any());
    }

    @Test
    @DisplayName("révocation (dette 61) : commandes en attente retirées, publiées gardées, services vidés, runs ouverts rendus")
    void revokeDevice() throws Exception {
        String d = device();
        String open = run(d, "pending");
        String running = run(d, "running");
        run(d, "complete");
        EdgeStore.Outgoing queued = message(d, open, null);
        EdgeStore.Outgoing sent = message(d, running, null);
        a.enqueue(queued, T0, T0).block();
        a.enqueue(sent, T0, T0).block();
        a.markSent(sent.id(), T0).block();
        a.addService(TENANT, d, running, "job", "{}", UUID.randomUUID().toString(), T0, T0).block();

        EdgeStore.Revoked revoked = a.revokeDevice(TENANT, d, T0.plusSeconds(1)).block();

        assertThat(revoked.messages()).as("le run en attente et le desired de addService").isEqualTo(2);
        assertThat(revoked.services()).isEqualTo(1);
        assertThat(revoked.openRuns()).extracting(EdgeStore.RunRef::runId).containsExactlyInAnyOrder(open, running);
        assertThat(a.state(queued.id()).block()).isEqualTo("withdrawn");
        assertThat(a.state(sent.id()).block()).as("déjà parti : on ne réécrit pas l'histoire").isEqualTo("sent");
        assertThat(a.desired(TENANT, d).block().services()).isEmpty();
        assertThat(a.revokeDevice(TENANT, "inconnu", T0).block().openRuns()).as("device inconnu : rien").isEmpty();
    }

    @Test
    @DisplayName("révocation : une commande remise en file pour un device supprimé n'est plus jamais reprise par l'éditeur")
    void nothingIsClaimedForADeletedDevice() throws Exception {
        String d = device();
        EdgeStore.Outgoing m = message(d, run(d, "pending"), null);
        a.enqueue(m, T0, T0).block();
        db.execute("delete from s_system.device where id = '" + d + "'");
        assertThat(a.claim(T0.plusSeconds(1), Duration.ofSeconds(30), 100).block())
                .extracting(EdgeStore.Outgoing::id).doesNotContain(m.id());
    }

    @Test
    @DisplayName("idempotence : huit présentations concurrentes du même événement → une seule acceptée")
    void eventClaimIsUnique() {
        String id = UUID.randomUUID().toString();
        List<Boolean> claims = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).claimEvent(TENANT, "device-x", id, "run", clock.get()).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(claims.stream().filter(Boolean::booleanValue).count()).isEqualTo(1);
        a.forgetEvent("device-x", id).block();
        assertThat(b.claimEvent(TENANT, "device-x", id, "run", clock.get()).block()).as("oublié après un échec : rejouable").isTrue();
    }

    @Test
    @DisplayName("journaux envoyés : doublons ignorés, relus par pages avec le curseur, curseur inchangé quand rien n'arrive")
    void shippedLogsPaginate() throws Exception {
        String d = device();
        String runId = run(d, "running");
        List<EdgeStore.LogLine> batch = List.of(new EdgeStore.LogLine(T0, "stdout", "un"), new EdgeStore.LogLine(T0, "stderr", "deux"));
        assertThat(a.appendLogs(TENANT, d, runId, 1, batch).block()).isEqualTo(2L);
        assertThat(b.appendLogs(TENANT, d, runId, 1, batch).block()).as("le même lot rejoué").isZero();
        a.appendLogs(TENANT, d, runId, 2, List.of(new EdgeStore.LogLine(T0.plusSeconds(1), "stdout", "trois"))).block();
        assertThat(a.logCount(TENANT, runId).block()).isEqualTo(3L);

        DeviceShippedLogsAdapter logs = new DeviceShippedLogsAdapter(a);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        JobRun jobRun = new JobRun();
        jobRun.setId(runId);
        PagedLogs first = logs.getLogs(tenant, new Job(), jobRun, EdgeTestKeys.agentDevice(d, EdgeTestKeys.p256()), null).block();
        assertThat(first.getLogs()).extracting(e -> e.getMessage()).containsExactly("un", "deux", "trois");
        assertThat(first.getLogs()).extracting(e -> e.getLevel()).containsExactly("info", "error", "info");
        PagedLogs next = logs.getLogs(tenant, new Job(), jobRun, null, first.getCursor()).block();
        assertThat(next.getLogs()).isEmpty();
        assertThat(next.getCursor()).isEqualTo(first.getCursor());

        a.appendLogs(TENANT, d, runId, 3, List.of(new EdgeStore.LogLine(T0.plusSeconds(2), "stdout", "quatre"))).block();
        PagedLogs after = logs.getLogs(tenant, new Job(), jobRun, null, first.getCursor()).block();
        assertThat(after.getLogs()).extracting(e -> e.getMessage()).containsExactly("quatre");
        assertThat(after.getCursor()).isNotEqualTo(first.getCursor());
    }

    @Test
    @DisplayName("code d'enrôlement : usage unique (huit consommations concurrentes → une), refusé une fois échu")
    void codesAreSingleUse() {
        String digest = keys.codeDigest("ABCD2345" + UUID.randomUUID().toString().substring(0, 4));
        a.saveCode(digest, TENANT, "enr-1", T0.plusSeconds(3600), T0).block();
        assertThat(b.findCode(digest).block()).isEqualTo(new EdgeStore.Code(TENANT, "enr-1", T0.plusSeconds(3600)));
        List<Boolean> consumed = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).consumeCode(digest, T0).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(consumed.stream().filter(Boolean::booleanValue).count()).isEqualTo(1);
        assertThat(a.findCode(digest).block()).isNull();

        String expired = keys.codeDigest("WXYZ6789" + UUID.randomUUID().toString().substring(0, 4));
        a.saveCode(expired, TENANT, "enr-2", T0.minusSeconds(1), T0.minusSeconds(3600)).block();
        assertThat(a.consumeCode(expired, T0).block()).isFalse();
    }

    @Test
    @DisplayName("état désiré : chaque changement avance la génération et range un desired ; l'instantané est complet")
    void desiredGenerations() throws Exception {
        String d = device();
        Instant now = clock.get();
        assertThat(a.addService(TENANT, d, "svc-1-" + d, "job", "{\"type\":\"docker\",\"mode\":\"service\"}", UUID.randomUUID().toString(), now, now).block()).isEqualTo(1L);
        assertThat(b.addService(TENANT, d, "svc-2-" + d, "job", "{\"type\":\"docker\",\"mode\":\"service\"}", UUID.randomUUID().toString(), now, now).block()).isEqualTo(2L);
        EdgeStore.Desired desired = a.desired(TENANT, d).block();
        assertThat(desired.generation()).isEqualTo(2L);
        assertThat(desired.services()).extracting(EdgeStore.Service::runId).containsExactlyInAnyOrder("svc-1-" + d, "svc-2-" + d);

        assertThat(a.removeService(TENANT, d, "svc-1-" + d, UUID.randomUUID().toString(), now).block()).isEqualTo(3L);
        assertThat(a.removeService(TENANT, d, "pas-un-service", UUID.randomUUID().toString(), now).block()).as("pas un service : rien").isNull();
        assertThat(a.desired(TENANT, d).block().services()).extracting(EdgeStore.Service::runId).containsExactly("svc-2-" + d);
        assertThat(a.isService(TENANT, "svc-2-" + d).block()).isTrue();

        // L'éditeur construit la commande desired au moment de publier : l'état COURANT, génération 3.
        CountingTransport transport = new CountingTransport();
        EdgePublisher p = publisher(a, transport, Mockito.mock(EdgeRunEvents.class));
        p.publishOnce().block();
        assertThat(transport.keys.stream().filter(k -> k.equals("graal.v1." + TENANT + "." + d + ".cmd")).count())
                .as("trois commandes desired pour ce device").isEqualTo(3);
        assertThat(a.presence(TENANT, d, true, "0.1.0", now).block()).isEqualTo(3L);
        assertThat(a.enqueueDesiredIfNone(TENANT, d, UUID.randomUUID().toString(), now).block()).isEqualTo(1L);
        assertThat(a.enqueueDesiredIfNone(TENANT, d, UUID.randomUUID().toString(), now).block()).as("déjà un desired en file").isZero();
    }

    // ── revue sécurité (2026-10-19) ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("empoisonné, sur le VRAI pilote : un kind de 17 caractères fait échouer l'insertion (SQLSTATE 22001), classée « données » → IGNORED")
    void aTooLongKindIsADataError() {
        Throwable error = org.assertj.core.api.Assertions.catchThrowable(
                () -> a.claimEvent(TENANT, "device-x", UUID.randomUUID().toString(), "k".repeat(17), clock.get()).block());
        assertThat(error).isNotNull();
        assertThat(EdgeEventConsumer.isPoison(error)).as("classée erreur de données : %s", error).isTrue();
    }

    @Test
    @DisplayName("journaux : 1 200 lignes écrites en 3 instructions (lots de 500), rejouées → 0 ; octets comptés ; purgés à leur heure de RÉCEPTION")
    void logsAreBatchedCountedAndPurged() throws Exception {
        String d = device();
        String runId = run(d, "running");
        List<EdgeStore.LogLine> batch = new java.util.ArrayList<>();
        for (int i = 0; i < 1_200; i++) {
            batch.add(new EdgeStore.LogLine(T0, i % 2 == 0 ? "stdout" : null, "ligne-" + i));
        }
        assertThat(a.appendLogs(TENANT, d, runId, 1, batch, T0).block()).isEqualTo(1_200L);
        assertThat(b.appendLogs(TENANT, d, runId, 1, batch, T0).block()).as("rejoué").isZero();
        EdgeStore.LogUsage usage = a.logUsage(TENANT, runId).block();
        assertThat(usage.lines()).isEqualTo(1_200L);
        assertThat(usage.bytes()).isEqualTo(batch.stream().mapToLong(l -> l.line().length()).sum());

        String recent = run(d, "running");
        a.appendLogs(TENANT, d, recent, 1, List.of(new EdgeStore.LogLine(T0, "stdout", "garde")), T0.plus(Duration.ofDays(40))).block();
        a.purge(T0.minus(Duration.ofDays(3650)), T0.minus(Duration.ofDays(3650)), T0.plus(Duration.ofDays(1)), T0.plus(Duration.ofDays(1))).block();
        assertThat(a.logCount(TENANT, runId).block()).as("reçues avant la limite : purgées").isZero();
        assertThat(a.logCount(TENANT, recent).block()).as("reçues après : gardées").isEqualTo(1L);
    }

    @Test
    @DisplayName("fin de run ATOMIQUE (transitionRun) : huit fins concurrentes à deux répliques → une seule gagne ; prestop puis complete passent ; un autre statut terminal non")
    void runEndIsAtomic() throws Exception {
        tools.jackson.databind.json.JsonMapper json = tools.jackson.databind.json.JsonMapper.builder().build();
        graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl ra =
                new graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), json);
        graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl rb =
                new graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), json);
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        String d = device();
        String runId = run(d, "running");
        String jobId = query("select job_id from s_system.run where id = '" + runId + "'");
        Job job = new Job();
        job.setId(jobId);

        List<Boolean> wins = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? ra : rb).transitionRun(tenant, job, jobRun(runId, "complete", i), true).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(wins.stream().filter(Boolean::booleanValue).count()).isEqualTo(1);
        assertThat(ra.transitionRun(tenant, job, jobRun(runId, "complete", 9), true).block()).as("fini : plus rien").isFalse();
        assertThat(ra.transitionRun(tenant, job, jobRun(runId, "failed", 9), true).block()).isFalse();

        String watched = run(d, "running");
        Job watchedJob = new Job();
        watchedJob.setId(query("select job_id from s_system.run where id = '" + watched + "'"));
        assertThat(ra.transitionRun(tenant, watchedJob, jobRun(watched, "complete", 1), false).block()).as("prestop (statut complete)").isTrue();
        assertThat(rb.transitionRun(tenant, watchedJob, jobRun(watched, "complete", 2), true).block()).as("complete au même statut").isTrue();
        assertThat(rb.transitionRun(tenant, watchedJob, jobRun(watched, "complete", 3), true).block()).as("complete rejoué").isFalse();
        assertThat(query("select status || ' ' || (finished_at is not null) from s_system.run where id = '" + watched + "'")).isEqualTo("complete true");

        String killed = run(d, "killed");
        Job killedJob = new Job();
        killedJob.setId(query("select job_id from s_system.run where id = '" + killed + "'"));
        assertThat(ra.transitionRun(tenant, killedJob, jobRun(killed, "running", 1), false).block()).as("tué puis running").isFalse();
        assertThat(ra.transitionRun(tenant, killedJob, jobRun(killed, "killed", 2), true).block()).as("tué (PATCH, non fini) puis killed du device : fini une fois").isTrue();
        assertThat(ra.transitionRun(tenant, killedJob, jobRun(killed, "killed", 3), true).block()).isFalse();
    }

    @Test
    @DisplayName("nonces broker : huit présentations concurrentes à deux répliques → deux admises (les deux appels d'un CONNECT) ; hors fenêtre → refus ; purgés")
    void brokerNonces() {
        String nonce = "nonce-" + UUID.randomUUID().toString().replace("-", "");
        Instant exp = T0.plusSeconds(360);
        List<Boolean> claims = Flux.range(0, 8)
                .flatMap(i -> (i % 2 == 0 ? a : b).claimBrokerNonce("device-n", nonce, T0, T0.minusSeconds(30), 2, exp).subscribeOn(Schedulers.boundedElastic()))
                .collectList().block(Duration.ofSeconds(30));
        assertThat(claims.stream().filter(Boolean::booleanValue).count()).isEqualTo(2);
        String late = "nonce-" + UUID.randomUUID().toString().replace("-", "");
        assertThat(a.claimBrokerNonce("device-n", late, T0, T0.minusSeconds(30), 2, exp).block()).isTrue();
        assertThat(b.claimBrokerNonce("device-n", late, T0.plusSeconds(31), T0.plusSeconds(1), 2, exp).block()).as("31 s plus tard").isFalse();
        assertThat(a.claimBrokerNonce("autre-device", nonce, T0, T0.minusSeconds(30), 2, exp).block()).as("par device").isTrue();
        a.purge(T0.minus(Duration.ofDays(3650)), T0.minus(Duration.ofDays(3650)), T0.minus(Duration.ofDays(3650)), exp.plusSeconds(301)).block();
        assertThat(a.claimBrokerNonce("device-n", nonce, exp.plusSeconds(302), exp.plusSeconds(272), 2, exp.plusSeconds(600)).block())
                .as("purgé après échéance : le jeton, lui, est expiré de toute façon").isTrue();
    }

    @Test
    @DisplayName("lot E4 : JobRun.delivery lu avec les runs, dans la MÊME requête ; sent → published ; absent pour un run sans commande")
    void runDeliveryIsJoined() throws Exception {
        graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl jobs =
                new graal.systems.system.storage.job.jdbc.R2dbcJobRepositoryAdapterImpl(db.newDatabaseClient(), tools.jackson.databind.json.JsonMapper.builder().build());
        Tenant tenant = new Tenant();
        tenant.setId(TENANT);
        String d = device();
        String runId = run(d, "pending");
        String jobId = query("select job_id from s_system.run where id = '" + runId + "'");
        Job job = new Job();
        job.setId(jobId);
        EdgeStore.Outgoing m = message(d, runId, null);
        a.enqueue(m, clock.get(), clock.get()).block();
        assertThat(jobs.findRunByJobIdAndRunId(tenant, jobId, runId).block().getDelivery().getState()).isEqualTo("queued");
        a.markSent(m.id(), T0.plusSeconds(5)).block();
        graal.systems.system.RunDelivery published = jobs.findRunByJobIdAndRunId(tenant, jobId, runId).block().getDelivery();
        assertThat(published.getState()).isEqualTo("published");
        assertThat(published.getAt()).isEqualTo(T0.plusSeconds(5));
        a.ack(TENANT, d, m.id(), "rejected", "POLICY_REGISTRY_DENIED: evil.example n'est pas autorisé", T0.plusSeconds(9)).block();
        List<JobRun> listed = jobs.findRunsByJobId(tenant, job).collectList().block();
        assertThat(listed).singleElement().satisfies(r -> {
            assertThat(r.getDelivery().getState()).isEqualTo("rejected");
            assertThat(r.getDelivery().getReason()).startsWith("POLICY_REGISTRY_DENIED");
            assertThat(r.getDelivery().getAt()).isEqualTo(T0.plusSeconds(9));
        });

        String bare = run(d, "running");
        String bareJob = query("select job_id from s_system.run where id = '" + bare + "'");
        assertThat(jobs.findRunByJobIdAndRunId(tenant, bareJob, bare).block().getDelivery()).as("sans commande (kubeconfig, infrastructure)").isNull();
    }

    private static String query(String sql) {
        return db.newDatabaseClient().sql(sql).map((row, meta) -> String.valueOf(row.get(0))).one().block();
    }

    private static JobRun jobRun(String id, String status, int seconds) {
        JobRun run = new JobRun();
        run.setId(id);
        run.setStatus(status);
        run.setUpdated(T0.plusSeconds(seconds));
        run.setMetadata(new graal.systems.core.Metadata());
        return run;
    }
}

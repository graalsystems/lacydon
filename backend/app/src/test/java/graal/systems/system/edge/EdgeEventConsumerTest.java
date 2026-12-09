package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Event;
import graal.systems.system.adapter.DeviceRepositoryAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/**
 * Le consommateur des événements (protocole v1 §3, §4.2) : enveloppe vérifiée contre la clé DU device, kid,
 * locataire et device de la clé de routage ; idempotence par {@code id} ; effets par {@code kind}.
 */
class EdgeEventConsumerTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");
    static final String T = "tenant-a";
    static final String D = "11111111-1111-4111-8111-111111111111";
    static final String OTHER = "22222222-2222-4222-8222-222222222222";
    static final String KEY = "graal.v1." + T + "." + D + ".evt";

    final KeyPair keys = EdgeTestKeys.p256();
    EdgeStore store;
    EdgeRunEvents runs;
    EdgeEventConsumer consumer;
    int wakes;

    @BeforeEach
    void setUp() {
        this.store = Mockito.mock(EdgeStore.class);
        this.runs = Mockito.mock(EdgeRunEvents.class);
        DeviceRepositoryAdapter devices = Mockito.mock(DeviceRepositoryAdapter.class);
        Mockito.when(devices.findDeviceById(any(Tenant.class), anyString())).thenAnswer(call -> {
            Tenant tenant = call.getArgument(0);
            return T.equals(tenant.getId()) && D.equals(call.getArgument(1)) ? Mono.just(EdgeTestKeys.agentDevice(D, this.keys)) : Mono.empty();
        });
        Mockito.when(this.store.claimEvent(anyString(), anyString(), anyString(), anyString(), any())).thenReturn(Mono.just(true));
        Mockito.when(this.store.forgetEvent(anyString(), anyString())).thenReturn(Mono.empty());
        Mockito.when(this.runs.emit(anyString(), anyString(), any(), anyString(), anyString(), anyString(), any(), any())).thenReturn(Mono.just(new Event()));
        Mockito.when(this.runs.fail(anyString(), anyString(), any(), anyString(), any(), any())).thenReturn(Mono.just(new Event()));
        this.consumer = new EdgeEventConsumer(this.store, devices, this.runs, EdgeSettings.defaults().withMaxLogLines(5), () -> NOW, () -> this.wakes++);
    }

    private EdgeEventConsumer.Outcome send(String routingKey, byte[] payload) {
        return this.consumer.handle(routingKey, EdgeTestKeys.envelope(payload, this.keys.getPrivate(), this.keys.getPublic())).block();
    }

    private EdgeEventConsumer.Outcome send(byte[] payload) {
        return send(KEY, payload);
    }

    @Test
    @DisplayName("presence : en ligne, version, et l'état désiré renvoyé si la génération appliquée est en retard")
    void presenceUpdatesTheDeviceAndResendsDesired() {
        Mockito.when(this.store.presence(T, D, true, "0.1.0", NOW)).thenReturn(Mono.just(3L));
        Mockito.when(this.store.enqueueDesiredIfNone(eq(T), eq(D), anyString(), eq(NOW))).thenReturn(Mono.just(1L));

        assertThat(send(EdgeTestKeys.message("presence", T, D, Map.of("online", true, "agent_version", "0.1.0", "generation_applied", 1))))
                .isEqualTo(EdgeEventConsumer.Outcome.PROCESSED);

        Mockito.verify(this.store).presence(T, D, true, "0.1.0", NOW);
        Mockito.verify(this.store).enqueueDesiredIfNone(eq(T), eq(D), anyString(), eq(NOW));
        assertThat(this.wakes).isEqualTo(1);
    }

    @Test
    @DisplayName("presence à jour : pas d'état désiré renvoyé")
    void presenceUpToDate() {
        Mockito.when(this.store.presence(T, D, true, null, NOW)).thenReturn(Mono.just(2L));
        send(EdgeTestKeys.message("presence", T, D, Map.of("online", true, "generation_applied", 2)));
        Mockito.verify(this.store, Mockito.never()).enqueueDesiredIfNone(anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("idempotence : le même id une seconde fois n'a AUCUN effet")
    void aReplayedEventHasNoEffect() {
        String id = UUID.randomUUID().toString();
        byte[] payload = EdgeTestKeys.message(id, "presence", T, D, Map.of("online", true));
        Mockito.when(this.store.presence(anyString(), anyString(), Mockito.anyBoolean(), any(), any())).thenReturn(Mono.just(0L));
        Mockito.when(this.store.claimEvent(T, D, id, "presence", NOW)).thenReturn(Mono.just(true), Mono.just(false));

        assertThat(send(payload)).isEqualTo(EdgeEventConsumer.Outcome.PROCESSED);
        assertThat(send(payload)).isEqualTo(EdgeEventConsumer.Outcome.DUPLICATE);

        Mockito.verify(this.store, Mockito.times(1)).presence(anyString(), anyString(), Mockito.anyBoolean(), any(), any());
    }

    @Test
    @DisplayName("un traitement en échec (base) oublie l'événement : le broker le redonnera, il sera rejoué")
    void aFailedTreatmentForgetsTheEvent() {
        String id = UUID.randomUUID().toString();
        Mockito.when(this.store.presence(anyString(), anyString(), Mockito.anyBoolean(), any(), any())).thenReturn(Mono.error(new IllegalStateException("base indisponible")));
        byte[] envelope = EdgeTestKeys.envelope(EdgeTestKeys.message(id, "presence", T, D, Map.of("online", true)), this.keys.getPrivate(), this.keys.getPublic());

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> this.consumer.handle(KEY, envelope).block()).hasMessageContaining("base indisponible");
        Mockito.verify(this.store).forgetEvent(D, id);
    }

    @Test
    @DisplayName("ignorés : enveloppe falsifiée, kid d'une autre clé, signée par un autre, locataire ou device ≠ clé de routage")
    void forgedEnvelopesAreIgnored() {
        byte[] payload = EdgeTestKeys.message("presence", T, D, Map.of("online", true));
        KeyPair other = EdgeTestKeys.p256();

        assertThat(this.consumer.handle(KEY, EdgeTestKeys.envelope(payload, other.getPrivate(), this.keys.getPublic())).block())
                .as("signée par une autre clé").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(this.consumer.handle(KEY, EdgeTestKeys.envelope(payload, other.getPrivate(), other.getPublic())).block())
                .as("kid d'une autre clé").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        byte[] forged = new EdgeEnvelope(EdgeTestKeys.message("presence", T, D, Map.of("online", false)),
                EdgeEnvelope.parse(EdgeTestKeys.envelope(payload, this.keys.getPrivate(), this.keys.getPublic())).sig(),
                EdgeCrypto.kid(this.keys.getPublic())).toJson();
        assertThat(this.consumer.handle(KEY, forged).block()).as("octets falsifiés sous une vraie signature").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(send(EdgeTestKeys.message("presence", "tenant-b", D, Map.of("online", true)))).as("locataire du message ≠ sujet").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(send(EdgeTestKeys.message("presence", T, OTHER, Map.of("online", true)))).as("device du message ≠ sujet").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(send("graal.v1." + T + "." + OTHER + ".evt", EdgeTestKeys.message("presence", T, OTHER, Map.of("online", true))))
                .as("le sujet d'un autre device (sa clé n'est pas celle-ci)").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(send("graal.v1." + T + "." + D + ".cmd", payload)).as("pas une clé d'événement").isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(this.consumer.ignoredCount()).isEqualTo(7);
        Mockito.verify(this.store, Mockito.never()).claimEvent(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("run : statut via EventManager (runAsSystem), avec résultats et code de sortie ; un run d'un AUTRE device est ignoré")
    void runEvents() {
        EdgeStore.RunRef mine = new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "pending");
        EdgeStore.RunRef theirs = new EdgeStore.RunRef("run-2", "job-1", "projet-1", OTHER, "pending");
        Mockito.when(this.store.run(T, "run-1")).thenReturn(Mono.just(mine));
        Mockito.when(this.store.run(T, "run-2")).thenReturn(Mono.just(theirs));

        assertThat(send(EdgeTestKeys.message("run", T, D, Map.of("run_id", "run-1", "status", "complete", "exit_code", 0,
                "results", Map.of("rows", 42))))).isEqualTo(EdgeEventConsumer.Outcome.PROCESSED);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> extra = ArgumentCaptor.forClass(Map.class);
        // L'heure de l'événement est celle de la PLATEFORME (revue sécurité) ; celle du device, hors fenêtre ici, n'est pas gardée.
        Mockito.verify(this.runs).emit(eq(T), eq(D), eq(mine), eq("complete"), eq("complete"), anyString(), eq(NOW), extra.capture());
        assertThat(extra.getValue()).doesNotContainKey("device_at");
        assertThat(extra.getValue()).containsEntry("exit_code", 0).containsKey("results");

        assertThat(send(EdgeTestKeys.message("run", T, D, Map.of("run_id", "run-2", "status", "running")))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        assertThat(send(EdgeTestKeys.message("run", T, D, Map.of("run_id", "run-1", "status", "bizarre")))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        Mockito.verify(this.runs, Mockito.times(1)).emit(anyString(), anyString(), any(), anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("ack rejected / expired d'une commande run : le run échoue (RUN_REJECTED / RUN_EXPIRED) ; accepted : état de livraison seulement")
    void acks() {
        EdgeStore.RunRef run = new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "pending");
        Mockito.when(this.store.run(T, "run-1")).thenReturn(Mono.just(run));
        Mockito.when(this.store.ack(eq(T), eq(D), eq("m-1"), eq("rejected"), eq("POLICY_REGISTRY_DENIED"), eq(NOW)))
                .thenReturn(Mono.just(new EdgeStore.Acked("run", "run-1", "job-1")));
        Mockito.when(this.store.ack(eq(T), eq(D), eq("m-2"), eq("expired"), any(), eq(NOW)))
                .thenReturn(Mono.just(new EdgeStore.Acked("run", "run-1", "job-1")));
        Mockito.when(this.store.ack(eq(T), eq(D), eq("m-3"), eq("accepted"), any(), eq(NOW)))
                .thenReturn(Mono.just(new EdgeStore.Acked("run", "run-1", "job-1")));

        send(EdgeTestKeys.message("ack", T, D, Map.of("message_id", "m-1", "outcome", "rejected", "reason", "POLICY_REGISTRY_DENIED")));
        Mockito.verify(this.runs).fail(eq(T), eq(D), eq(run), eq(EdgeRunEvents.RUN_REJECTED), eq("POLICY_REGISTRY_DENIED"), any());
        send(EdgeTestKeys.message("ack", T, D, Map.of("message_id", "m-2", "outcome", "expired")));
        Mockito.verify(this.runs).fail(eq(T), eq(D), eq(run), eq(EdgeRunEvents.RUN_EXPIRED), any(), any());
        send(EdgeTestKeys.message("ack", T, D, Map.of("message_id", "m-3", "outcome", "accepted")));
        Mockito.verify(this.runs, Mockito.times(2)).fail(anyString(), anyString(), any(), anyString(), any(), any());
        assertThat(send(EdgeTestKeys.message("ack", T, D, Map.of("message_id", "m-4", "outcome", "peut-être")))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
    }

    @Test
    @DisplayName("log : lignes rangées, plafond par run, lot gzip+base64 décompressé (borné)")
    void logs() throws Exception {
        EdgeStore.RunRef run = new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "running");
        Mockito.when(this.store.run(T, "run-1")).thenReturn(Mono.just(run));
        Mockito.when(this.store.logUsage(T, "run-1")).thenReturn(Mono.just(new EdgeStore.LogUsage(3, 0)));
        Mockito.when(this.store.appendLogs(eq(T), eq(D), eq("run-1"), anyLong(), ArgumentMatchers.anyList(), any())).thenReturn(Mono.just(2L));
        long t0 = NOW.minusSeconds(60).toEpochMilli();

        send(EdgeTestKeys.message("log", T, D, Map.of("run_id", "run-1", "seq", 7, "lines", List.of(
                Map.of("t", t0 + 123, "s", "stdout", "l", "un"),
                Map.of("t", t0 + 124, "s", "stderr", "l", "deux"),
                Map.of("t", t0 + 125, "s", "stdout", "l", "trois")))));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EdgeStore.LogLine>> lines = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.store).appendLogs(eq(T), eq(D), eq("run-1"), eq(7L), lines.capture(), eq(NOW));
        assertThat(lines.getValue()).as("plafond 5, 3 déjà là : 2 gardées").extracting(EdgeStore.LogLine::line).containsExactly("un", "deux");
        assertThat(lines.getValue().get(0).at()).isEqualTo(Instant.ofEpochMilli(t0 + 123));

        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(EdgeJson.write(List.of(Map.of("t", t0 + 1_000, "s", "stdout", "l", "compressée"))));
        }
        Mockito.when(this.store.logUsage(T, "run-1")).thenReturn(Mono.just(new EdgeStore.LogUsage(0, 0)));
        send(EdgeTestKeys.message("log", T, D, Map.of("run_id", "run-1", "seq", 8, "enc", "gzip+base64",
                "data", Base64.getEncoder().encodeToString(gz.toByteArray()))));
        Mockito.verify(this.store).appendLogs(eq(T), eq(D), eq("run-1"), eq(8L), lines.capture(), eq(NOW));
        assertThat(lines.getValue()).extracting(EdgeStore.LogLine::line).containsExactly("compressée");
    }

    @Test
    @DisplayName("log : une bombe de décompression est refusée")
    void zipBombIsRefused() throws Exception {
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            byte[] zeros = new byte[1024 * 1024];
            for (int i = 0; i < 6; i++) {
                out.write(zeros);
            }
        }
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> EdgeEventConsumer.inflate(Base64.getEncoder().encodeToString(gz.toByteArray())))
                .hasMessageContaining("LOG_INVALID");
    }

    @Test
    @DisplayName("un kind inconnu est ignoré (évolution additive)")
    void unknownKind() {
        assertThat(send(EdgeTestKeys.message("telemetry", T, D, Map.of()))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
    }

    // ── revue sécurité (2026-10-19) : message empoisonné ──────────────────────────────────────────

    @Test
    @DisplayName("empoisonné : un kind de 40 caractères est ignoré AVANT toute écriture (device_event.kind est un VARCHAR(16))")
    void aLongKindIsRefusedBeforeAnyWrite() {
        assertThat(send(EdgeTestKeys.message("k".repeat(40), T, D, Map.of()))).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        Mockito.verify(this.store, Mockito.never()).claimEvent(anyString(), anyString(), anyString(), anyString(), any());
        assertThat(this.consumer.ignoredCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("empoisonné : une erreur de DONNÉES de PostgreSQL (SQLSTATE 22001, 22008, 23505) est acquittée IGNORED, pas redonnée ni oubliée")
    void aDataErrorIsIgnoredNotRequeued() {
        for (String state : List.of("22001", "22008", "23505")) {
            Mockito.when(this.store.presence(anyString(), anyString(), Mockito.anyBoolean(), any(), any()))
                    .thenReturn(Mono.error(new org.springframework.dao.DataAccessResourceFailureException("refus",
                            new io.r2dbc.spi.R2dbcNonTransientResourceException("donnée refusée", state))));
            assertThat(send(EdgeTestKeys.message("presence", T, D, Map.of("online", true)))).as(state).isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        }
        Mockito.verify(this.store, Mockito.never()).forgetEvent(anyString(), anyString());
        assertThat(this.consumer.ignoredCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("transitoire : une base injoignable (SQLSTATE 08006, ou sans état) remonte, l'événement est oublié pour être redonné")
    void aConnectionErrorIsStillRequeued() {
        Mockito.when(this.store.presence(anyString(), anyString(), Mockito.anyBoolean(), any(), any()))
                .thenReturn(Mono.error(new io.r2dbc.spi.R2dbcNonTransientResourceException("connexion perdue", "08006")));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> send(EdgeTestKeys.message("presence", T, D, Map.of("online", true))))
                .hasMessageContaining("connexion perdue");
        Mockito.verify(this.store).forgetEvent(anyString(), anyString());
        assertThat(EdgeEventConsumer.isPoison(new org.springframework.dao.DataAccessResourceFailureException("pool fermé"))).isFalse();
        assertThat(EdgeEventConsumer.isPoison(new IllegalStateException("Timeout on blocking read"))).isFalse();
    }

    @Test
    @DisplayName("heures du device bornées : at absurde → heure plateforme, sans device_at ; t de log hors plage timestamptz → heure de réception")
    void deviceTimesAreBounded() {
        EdgeStore.RunRef mine = new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "running");
        Mockito.when(this.store.run(T, "run-1")).thenReturn(Mono.just(mine));
        for (Object at : List.<Object>of(Long.MAX_VALUE, 9_000_000_000_000_000L, -5L, "2026-10-19T10:00:00Z")) {
            send(EdgeTestKeys.message(UUID.randomUUID().toString(), "run", T, D, at, Map.of("run_id", "run-1", "status", "running")));
        }
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> extra = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(this.runs, Mockito.times(4)).emit(eq(T), eq(D), eq(mine), eq("started"), eq("running"), anyString(), eq(NOW), extra.capture());
        assertThat(extra.getAllValues()).allSatisfy(m -> assertThat(m).doesNotContainKey("device_at"));

        long inWindow = NOW.minusSeconds(30).toEpochMilli();
        send(EdgeTestKeys.message(UUID.randomUUID().toString(), "run", T, D, inWindow, Map.of("run_id", "run-1", "status", "running")));
        Mockito.verify(this.runs, Mockito.times(5)).emit(eq(T), eq(D), eq(mine), eq("started"), eq("running"), anyString(), eq(NOW), extra.capture());
        assertThat(extra.getValue()).as("dans la fenêtre : gardée en métadonnée").containsEntry("device_at", inWindow);

        for (Object t : List.<Object>of(9.0e18, 1.0e300, "+999999999-12-31T23:59:59Z", "-100000-01-01T00:00:00Z", NOW.plusSeconds(7200).toEpochMilli())) {
            assertThat(EdgeEventConsumer.time(EdgeJson.MAPPER.valueToTree(t), NOW)).as(String.valueOf(t)).isEqualTo(NOW);
        }
        assertThat(EdgeEventConsumer.time(EdgeJson.MAPPER.valueToTree(NOW.minusSeconds(5).toEpochMilli()), NOW)).isEqualTo(NOW.minusSeconds(5));
    }

    @Test
    @DisplayName("un NUL dans une ligne de journal (refusé par PostgreSQL dans un TEXT) devient U+FFFD")
    void nulCharactersAreReplaced() {
        assertThat(EdgeEventConsumer.abbreviate("a\u0000b", 10)).isEqualTo("a\uFFFDb");
    }

    // ── revue sécurité (2026-10-19) : rejeu d'une fin de run ─────────────────────────────────────

    @Test
    @DisplayName("rejeu : « complete » renvoyé avec un NOUVEL id sur un run déjà fini → ignoré, EventManager jamais appelé")
    void aFinishedRunIgnoresAReplayedEnd() {
        for (String status : List.of("complete", "failed", "killed")) {
            Mockito.when(this.store.run(T, "run-fini")).thenReturn(Mono.just(new EdgeStore.RunRef("run-fini", "job-1", "projet-1", D, status)));
            for (int i = 0; i < 3; i++) {
                assertThat(send(EdgeTestKeys.message(UUID.randomUUID().toString(), "run", T, D, NOW.toEpochMilli() + i,
                        Map.of("run_id", "run-fini", "status", "complete", "results", Map.of("rows", i)))))
                        .isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
            }
        }
        Mockito.verify(this.runs, Mockito.never()).emit(anyString(), anyString(), any(), anyString(), anyString(), anyString(), any(), any());
    }

    // ── revue sécurité (2026-10-19) : journaux ───────────────────────────────────────────────────

    @Test
    @DisplayName("log : plafond en OCTETS par run, en plus des lignes")
    void logsAreCappedInBytes() {
        EdgeEventConsumer small = new EdgeEventConsumer(this.store, Mockito.mock(DeviceRepositoryAdapter.class, call -> Mono.just(EdgeTestKeys.agentDevice(D, this.keys))),
                this.runs, EdgeSettings.defaults().withMaxLogBytes(10), () -> NOW, () -> {
        });
        Mockito.when(this.store.run(T, "run-1")).thenReturn(Mono.just(new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "running")));
        Mockito.when(this.store.logUsage(T, "run-1")).thenReturn(Mono.just(new EdgeStore.LogUsage(1, 7)));
        Mockito.when(this.store.appendLogs(eq(T), eq(D), eq("run-1"), anyLong(), ArgumentMatchers.anyList(), any())).thenReturn(Mono.just(1L));
        byte[] payload = EdgeTestKeys.message("log", T, D, Map.of("run_id", "run-1", "seq", 1, "lines", List.of("un", "deux", "trois")));
        small.handle(KEY, EdgeTestKeys.envelope(payload, this.keys.getPrivate(), this.keys.getPublic())).block();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EdgeStore.LogLine>> lines = ArgumentCaptor.forClass(List.class);
        Mockito.verify(this.store).appendLogs(eq(T), eq(D), eq("run-1"), eq(1L), lines.capture(), eq(NOW));
        assertThat(lines.getValue()).as("7 octets déjà là, plafond 10 : « un » tient, « deux » non").extracting(EdgeStore.LogLine::line).containsExactly("un");
        assertThat(EdgeEventConsumer.capped(List.of(new EdgeStore.LogLine(NOW, null, "é")), 10, 1)).as("UTF-8 : é = 2 octets").isEmpty();
    }

    @Test
    @DisplayName("log : refusé s'il arrive plus de 10 min après la fin du run ; accepté avant")
    void lateLogsAreRefused() {
        Mockito.when(this.store.logUsage(T, "run-1")).thenReturn(Mono.just(new EdgeStore.LogUsage(0, 0)));
        Mockito.when(this.store.appendLogs(eq(T), eq(D), eq("run-1"), anyLong(), ArgumentMatchers.anyList(), any())).thenReturn(Mono.just(1L));
        Mockito.when(this.store.run(T, "run-1"))
                .thenReturn(Mono.just(new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "complete", NOW.minusSeconds(11 * 60))));
        assertThat(send(EdgeTestKeys.message("log", T, D, Map.of("run_id", "run-1", "seq", 1, "lines", List.of("tard")))))
                .isEqualTo(EdgeEventConsumer.Outcome.IGNORED);
        Mockito.verify(this.store, Mockito.never()).appendLogs(anyString(), anyString(), anyString(), anyLong(), ArgumentMatchers.anyList(), any());

        Mockito.when(this.store.run(T, "run-1"))
                .thenReturn(Mono.just(new EdgeStore.RunRef("run-1", "job-1", "projet-1", D, "complete", NOW.minusSeconds(5 * 60))));
        assertThat(send(EdgeTestKeys.message("log", T, D, Map.of("run_id", "run-1", "seq", 2, "lines", List.of("à temps")))))
                .isEqualTo(EdgeEventConsumer.Outcome.PROCESSED);
    }
}

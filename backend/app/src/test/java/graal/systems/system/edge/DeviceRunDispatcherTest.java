package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import graal.systems.core.Tenant;
import graal.systems.system.BashOptions;
import graal.systems.system.Device;
import graal.systems.system.DockerOptions;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;

/** Le chemin d'un run vers un device agent : échéance, retenue, refus, kill, service. */
class DeviceRunDispatcherTest {

    static final Instant NOW = Instant.parse("2026-10-19T10:00:00Z");

    EdgeStore store;
    EdgeRunSpecBuilder specs;
    final Tenant tenant = new Tenant();
    final Device device = EdgeTestKeys.agentDevice("dev-1", EdgeTestKeys.p256());
    int wakes;

    @BeforeEach
    void setUp() {
        this.tenant.setId("tenant-a");
        this.store = Mockito.mock(EdgeStore.class);
        this.specs = Mockito.mock(EdgeRunSpecBuilder.class);
        Mockito.when(this.store.enqueue(any(), any(), any())).thenReturn(Mono.empty());
        Mockito.when(this.store.release(anyString(), anyString(), any())).thenReturn(Mono.just(1L));
    }

    DeviceRunDispatcher dispatcher(EdgeSettings settings, EdgeKeys keys) {
        return new DeviceRunDispatcher(settings, keys, this.store, this.specs, null, () -> NOW, () -> this.wakes++);
    }

    static Job bashJob() {
        Job job = new Job();
        job.setId("job-1");
        job.setProjectId("projet-1");
        BashOptions options = new BashOptions();
        options.setLines(List.of("true"));
        job.setOptions(options);
        return job;
    }

    static JobRun run() {
        JobRun run = new JobRun();
        run.setId("run-1");
        run.setDeviceId("dev-1");
        return run;
    }

    @Test
    @DisplayName("run ponctuel : commande run en file, RETENUE, not_after = maintenant + 24 h (défaut), statut pending ; release la libère")
    void batchRunIsQueuedWithItsDeadline() {
        Mockito.when(this.specs.build(any(), any(), any(), any(), any())).thenReturn(Mono.just(Map.of("type", "bash", "mode", "batch")));
        DeviceRunDispatcher dispatcher = dispatcher(EdgeSettings.defaults(), EdgeKeys.of(EdgeTestKeys.p256().getPrivate()));

        JobRun run = dispatcher.dispatch(this.tenant, this.device, bashJob(), run()).block();

        assertThat(run.getStatus()).isEqualTo("pending");
        ArgumentCaptor<EdgeStore.Outgoing> message = ArgumentCaptor.forClass(EdgeStore.Outgoing.class);
        Mockito.verify(this.store).enqueue(message.capture(), eq(NOW.plusSeconds(30)), eq(NOW));
        assertThat(message.getValue().kind()).isEqualTo("run");
        assertThat(message.getValue().notAfter()).isEqualTo(NOW.plus(Duration.ofHours(24)));
        JsonNode payload = EdgeJson.read(message.getValue().payload().getBytes(StandardCharsets.UTF_8));
        assertThat(payload.get("v").asInt()).isEqualTo(1);
        assertThat(payload.get("kind").asString()).isEqualTo("run");
        assertThat(payload.get("tenant").asString()).isEqualTo("tenant-a");
        assertThat(payload.get("device").asString()).isEqualTo("dev-1");
        assertThat(payload.get("not_after").asLong()).isEqualTo(NOW.plus(Duration.ofHours(24)).getEpochSecond());
        assertThat(payload.get("body").get("run_id").asString()).isEqualTo("run-1");
        assertThat(payload.get("body").get("spec").get("type").asString()).isEqualTo("bash");

        dispatcher.release(this.tenant, this.device, run).block();
        Mockito.verify(this.store).release("tenant-a", "run-1", NOW);
        assertThat(this.wakes).isEqualTo(1);
    }

    @Test
    @DisplayName("graal.edge.run.not-after est réglable")
    void notAfterIsConfigurable() {
        Mockito.when(this.specs.build(any(), any(), any(), any(), any())).thenReturn(Mono.just(Map.of("type", "bash", "mode", "batch")));
        dispatcher(EdgeSettings.defaults().withNotAfter(Duration.ofMinutes(10)), EdgeKeys.of(EdgeTestKeys.p256().getPrivate()))
                .dispatch(this.tenant, this.device, bashJob(), run()).block();
        ArgumentCaptor<EdgeStore.Outgoing> message = ArgumentCaptor.forClass(EdgeStore.Outgoing.class);
        Mockito.verify(this.store).enqueue(message.capture(), any(), any());
        assertThat(message.getValue().notAfter()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
    }

    @Test
    @DisplayName("mode agent coupé (drapeau ou clé) : refus nommé EDGE_DISABLED, rien en file")
    void disabled() {
        EdgeSettings off = new EdgeSettings(false, "", "", "/", Duration.ofHours(24), Duration.ofSeconds(30), 1 << 20, 10, Duration.ofHours(24),
                Duration.ofSeconds(2), Duration.ofMinutes(1), "p");
        assertThat(dispatcher(off, EdgeKeys.of(EdgeTestKeys.p256().getPrivate())).refusal(this.device, bashJob()))
                .hasValueSatisfying(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("EDGE_DISABLED"));
        DeviceRunDispatcher noKey = dispatcher(EdgeSettings.defaults(), EdgeKeys.disabled("no key"));
        assertThatThrownBy(() -> noKey.dispatch(this.tenant, this.device, bashJob(), run()).block())
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("EDGE_DISABLED"));
        Mockito.verify(this.store, Mockito.never()).enqueue(any(), any(), any());
    }

    @Test
    @DisplayName("commande trop grosse : DEVICE_SPEC_TOO_LARGE, rien en file")
    void tooLarge() {
        Mockito.when(this.specs.build(any(), any(), any(), any(), any())).thenReturn(Mono.just(Map.of("type", "bash", "mode", "batch", "x", "y".repeat(4096))));
        assertThatThrownBy(() -> dispatcher(EdgeSettings.defaults().withMaxMessageBytes(1024), EdgeKeys.of(EdgeTestKeys.p256().getPrivate()))
                .dispatch(this.tenant, this.device, bashJob(), run()).block())
                .satisfies(e -> assertThat(((InternalException) e).getError().getCode()).isEqualTo("DEVICE_SPEC_TOO_LARGE"));
        Mockito.verify(this.store, Mockito.never()).enqueue(any(), any(), any());
    }

    @Test
    @DisplayName("kill d'un run jamais publié : commande retirée, aucun cancel ; déjà publié : cancel")
    void kill() {
        DeviceRunDispatcher dispatcher = dispatcher(EdgeSettings.defaults(), EdgeKeys.of(EdgeTestKeys.p256().getPrivate()));
        Mockito.when(this.store.isService("tenant-a", "run-1")).thenReturn(Mono.just(false));
        Mockito.when(this.store.withdrawRun("tenant-a", "run-1", NOW)).thenReturn(Mono.just(true));
        dispatcher.cancel(this.tenant, this.device, bashJob(), run()).block();
        Mockito.verify(this.store, Mockito.never()).enqueue(any(), any(), any());

        Mockito.when(this.store.withdrawRun("tenant-a", "run-1", NOW)).thenReturn(Mono.just(false));
        dispatcher.cancel(this.tenant, this.device, bashJob(), run()).block();
        ArgumentCaptor<EdgeStore.Outgoing> message = ArgumentCaptor.forClass(EdgeStore.Outgoing.class);
        Mockito.verify(this.store).enqueue(message.capture(), eq(NOW), eq(NOW));
        assertThat(message.getValue().kind()).isEqualTo("cancel");
        assertThat(EdgeJson.read(message.getValue().payload()).get("body").get("run_id").asString()).isEqualTo("run-1");
    }

    @Test
    @DisplayName("service continu : état désiré (génération + 1) au lieu d'une commande run ; kill → l'état désiré sans lui")
    void services() {
        Job job = new Job();
        job.setId("job-2");
        job.setProjectId("projet-1");
        job.setContinuous(true);
        DockerOptions options = new DockerOptions();
        options.setImage("registry.example.com/client/svc:1");
        job.setOptions(options);
        Mockito.when(this.specs.build(any(), any(), any(), any(), any())).thenReturn(Mono.just(Map.of("type", "docker", "mode", "service")));
        Mockito.when(this.store.addService(eq("tenant-a"), eq("dev-1"), eq("run-1"), eq("job-2"), anyString(), anyString(), any(), any()))
                .thenReturn(Mono.just(4L));
        DeviceRunDispatcher dispatcher = dispatcher(EdgeSettings.defaults(), EdgeKeys.of(EdgeTestKeys.p256().getPrivate()));

        assertThat(dispatcher.dispatch(this.tenant, this.device, job, run()).block().getStatus()).isEqualTo("pending");
        ArgumentCaptor<String> spec = ArgumentCaptor.forClass(String.class);
        Mockito.verify(this.store).addService(eq("tenant-a"), eq("dev-1"), eq("run-1"), eq("job-2"), spec.capture(), anyString(), any(), any());
        assertThat(EdgeJson.read(spec.getValue()).get("run_id").asString()).isEqualTo("run-1");
        Mockito.verify(this.store, Mockito.never()).enqueue(any(), any(), any());

        Mockito.when(this.store.isService("tenant-a", "run-1")).thenReturn(Mono.just(true));
        Mockito.when(this.store.removeService(eq("tenant-a"), eq("dev-1"), eq("run-1"), anyString(), eq(NOW))).thenReturn(Mono.just(5L));
        dispatcher.cancel(this.tenant, this.device, job, run()).block();
        Mockito.verify(this.store).removeService(eq("tenant-a"), eq("dev-1"), eq("run-1"), anyString(), eq(NOW));
    }
}

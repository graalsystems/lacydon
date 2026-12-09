package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Utils;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.fabric8.kubernetes.api.model.ContainerStateBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import io.fabric8.mockwebserver.Context;
import io.fabric8.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link RunEventWatcher#endJournal} (2026-11-26) : le journal lu AVANT l'événement qui pose le statut terminal. La fin
 * d'un run n'attend JAMAIS des résultats qu'un conteneur terminé ne publiera plus ; elle n'attend, bornée par
 * {@code resultsWait}, que si le conteneur principal tourne encore (délai du Job dépassé, pod en cours d'arrêt) ou si
 * son état ou son journal sont illisibles.
 */
class RunEndJournalTest {

    private static final String NS = "graal-run";
    private static final Map<String, Object> RESULTS = Map.of("rows", 7);

    private final KubernetesMockServer server = new KubernetesMockServer(new Context(), new MockWebServer(), new HashMap<>(),
            new KubernetesCrudDispatcher(), false);
    private KubernetesClient client;

    /** Les états successifs du conteneur principal ; le dernier se répète. */
    private final Deque<RunEventWatcher.DriverState> states = new ArrayDeque<>();
    /** Les journaux successifs (résultats ou {@code null} = journal illisible) ; le dernier se répète. */
    private final Deque<RunEventWatcher.RunJournal> journals = new ArrayDeque<>();
    private final AtomicInteger journalReads = new AtomicInteger();

    @BeforeEach
    void start() {
        this.server.init();
        this.client = this.server.createClient();
    }

    @AfterEach
    void stop() {
        this.client.close();
        this.server.destroy();
    }

    private RunEventWatcher bare() {
        return new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), new NamespaceUtils(), Mockito.mock(TenantRegistryAdapter.class),
                Mockito.mock(InfrastructureRepositoryAdapter.class), Mockito.mock(EventManagerInputPort.class), Mockito.mock(LeaderElection.class),
                Mockito.mock(ReplicaBus.class), false, 60, "", false);
    }

    /** Un watcher dont le journal et l'état du conteneur suivent les files du test. */
    private RunEventWatcher scripted(Duration wait) {
        RunEventWatcher watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), new NamespaceUtils(),
                Mockito.mock(TenantRegistryAdapter.class), Mockito.mock(InfrastructureRepositoryAdapter.class),
                Mockito.mock(EventManagerInputPort.class), Mockito.mock(LeaderElection.class), Mockito.mock(ReplicaBus.class),
                false, 60, "", false) {
            @Override
            RunJournal journal(KubernetesClient client, String namespace, String jobId, String runId) {
                journalReads.incrementAndGet();
                return journals.size() > 1 ? journals.poll() : journals.peek();
            }

            @Override
            DriverState driverState(KubernetesClient client, String namespace, String jobId, String runId) {
                return states.size() > 1 ? states.poll() : states.peek();
            }
        };
        watcher.resultsWait = wait;
        watcher.resultsPoll = Duration.ofMillis(50);
        return watcher;
    }

    private static RunEventWatcher.RunJournal with(Map<String, Object> results) {
        return new RunEventWatcher.RunJournal(results, Map.of());
    }

    private static long millis(Runnable r) {
        long start = System.nanoTime();
        r.run();
        return (System.nanoTime() - start) / 1_000_000;
    }

    @Test
    @DisplayName("résultats lus du premier coup : rendus, sans relire l'état du pod")
    void resultsAtOnce() {
        this.journals.add(with(RESULTS));
        this.states.add(RunEventWatcher.DriverState.RUNNING);
        RunEventWatcher watcher = scripted(Duration.ofSeconds(5));
        assertThat(watcher.endJournal(this.client, NS, "job-1", "run-1").results()).isEqualTo(RESULTS);
        assertThat(this.journalReads).hasValue(1);
    }

    @Test
    @DisplayName("conteneur terminé SANS résultats : aucune attente — il n'en publiera plus")
    void aFinishedContainerWithoutResultsIsNotAwaited() {
        this.journals.add(with(null));
        this.states.add(RunEventWatcher.DriverState.DONE);
        RunEventWatcher watcher = scripted(Duration.ofSeconds(5));
        long elapsed = millis(() -> assertThat(watcher.endJournal(this.client, NS, "job-1", "run-1").results()).isNull());
        assertThat(elapsed).as("pas de délai pour un run qui ne publie rien").isLessThan(1_000);
        assertThat(this.journalReads).hasValue(1);
    }

    @Test
    @DisplayName("conteneur encore en marche à la fin du Job, qui publie puis s'arrête : ses résultats partent avec le statut terminal")
    void aStoppingContainerIsAwaitedUntilItEnds() {
        this.journals.add(with(null));
        this.journals.add(with(RESULTS));
        this.states.add(RunEventWatcher.DriverState.RUNNING);
        this.states.add(RunEventWatcher.DriverState.RUNNING);
        this.states.add(RunEventWatcher.DriverState.RUNNING);
        this.states.add(RunEventWatcher.DriverState.DONE);
        RunEventWatcher watcher = scripted(Duration.ofSeconds(5));
        assertThat(watcher.endJournal(this.client, NS, "job-1", "run-1").results()).isEqualTo(RESULTS);
        assertThat(this.journalReads).as("relu une fois le conteneur arrêté, pas à chaque pas").hasValue(2);
    }

    @Test
    @DisplayName("conteneur qui ne s'arrête pas : l'attente est BORNÉE par resultsWait, puis le run finit sans résultats")
    void theWaitIsBounded() {
        this.journals.add(with(null));
        this.states.add(RunEventWatcher.DriverState.RUNNING);
        RunEventWatcher watcher = scripted(Duration.ofMillis(400));
        long elapsed = millis(() -> assertThat(watcher.endJournal(this.client, NS, "job-1", "run-1").results()).isNull());
        assertThat(elapsed).isBetween(300L, 2_000L);
        assertThat(this.journalReads).as("première lecture + dernière lecture à l'échéance").hasValue(2);
    }

    @Test
    @DisplayName("journal ou état illisibles (apiserver qui hoquette) : relus dans la borne")
    void anUnreadableJournalIsRetried() {
        this.journals.add(with(null));
        this.journals.add(with(RESULTS));
        this.states.add(RunEventWatcher.DriverState.UNREADABLE);
        this.states.add(RunEventWatcher.DriverState.DONE);
        RunEventWatcher watcher = scripted(Duration.ofSeconds(5));
        assertThat(watcher.endJournal(this.client, NS, "job-1", "run-1").results()).isEqualTo(RESULTS);
    }

    private Pod pod(String name, boolean running) {
        String driver = Utils.sig40("job-1", "run-1") + "-driver";
        ContainerStateBuilder state = new ContainerStateBuilder();
        if (running) {
            state.withNewRunning().withStartedAt("2026-11-26T10:00:00Z").endRunning();
        } else {
            state.withNewTerminated().withExitCode(0).endTerminated();
        }
        return new PodBuilder().withNewMetadata().withNamespace(NS).withName(name)
                .addToLabels(KubernetesUtils.RUN_ID, "run-1").addToLabels(KubernetesUtils.POD_TYPE, "main").endMetadata()
                .withNewStatus().addNewContainerStatus().withName(driver).withState(state.build()).endContainerStatus()
                .addNewContainerStatus().withName("krb5-renew").withNewState().withNewRunning().endRunning().endState().endContainerStatus()
                .endStatus().build();
    }

    @Test
    @DisplayName("driverState lit le conteneur <clé>-driver des pods principaux du run : en marche, terminé, aucun pod")
    void driverStateReadsTheMainContainer() {
        RunEventWatcher watcher = bare();
        assertThat(watcher.driverState(this.client, NS, "job-1", "run-1")).isEqualTo(RunEventWatcher.DriverState.DONE);
        this.client.pods().inNamespace(NS).resource(pod("p-done", false)).create();
        assertThat(watcher.driverState(this.client, NS, "job-1", "run-1"))
                .as("un sidecar encore en marche ne compte pas").isEqualTo(RunEventWatcher.DriverState.DONE);
        this.client.pods().inNamespace(NS).resource(pod("p-running", true)).create();
        assertThat(watcher.driverState(this.client, NS, "job-1", "run-1")).isEqualTo(RunEventWatcher.DriverState.RUNNING);
    }
}

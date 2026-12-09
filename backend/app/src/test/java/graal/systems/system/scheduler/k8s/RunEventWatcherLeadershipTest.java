package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.KubernetesTarget;
import graal.systems.core.SharedConstants;
import graal.systems.core.Tenant;
import graal.systems.jdbc.cluster.PostgresLeaderElection;
import graal.systems.jdbc.cluster.PostgresReplicaBus;
import graal.systems.jdbc.cluster.ReplicaTestDatabase;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Infrastructure;
import graal.systems.system.JobRun;
import graal.systems.system.RunWithJob;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.JobRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static graal.systems.jdbc.cluster.ReplicaTestDatabase.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Audit R3.6 : deux {@link RunEventWatcher} — deux élections par verrou consultatif, deux bus —
 * sur la MÊME base PostgreSQL, comme deux pods. UN SEUL ouvre des watches ; à sa démission,
 * l'autre les reprend ; un run lancé sur le non-leader fait ouvrir le watch par le leader.
 *
 * <p>Kubernetes est simulé (aucun client) : on observe quelles infrastructures chaque réplique
 * SUIT, pas les événements eux-mêmes — leur traduction est éprouvée ailleurs, et leur idempotence
 * tient à la contrainte {@code event_3_constraint_1}.</p>
 */
class RunEventWatcherLeadershipTest {

    private static ReplicaTestDatabase db;
    private final List<AutoCloseable> opened = new CopyOnWriteArrayList<>();
    private final List<RunEventWatcher> watchers = new CopyOnWriteArrayList<>();
    private final List<Infrastructure> infrastructures = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void base() throws Exception {
        db = ReplicaTestDatabase.create("cluster_watcher");
    }

    @AfterEach
    void fermer() throws Exception {
        this.watchers.forEach(RunEventWatcher::stop);
        for (AutoCloseable c : this.opened) {
            c.close();
        }
    }

    private static Infrastructure infrastructure(String id) {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(id);
        infrastructure.setName(id);
        infrastructure.setTarget(new KubernetesTarget());
        return infrastructure;
    }

    /** Un « pod » : son élection, son bus, son watcher. */
    private record Pod(RunEventWatcher watcher, PostgresLeaderElection election) {
        Set<String> watched() {
            return this.watcher.watchedInfrastructures();
        }
    }

    private Pod pod(String name) {
        PostgresLeaderElection election = new PostgresLeaderElection("run-watcher", 0x7465737400000057L, db.connections(name + "-leader"), Duration.ofMillis(200));
        election.start();
        PostgresReplicaBus bus = new PostgresReplicaBus(db.connections(name + "-bus"), db.newDatabaseClient(), Duration.ofMillis(100));
        bus.start();
        this.opened.add(election);
        this.opened.add(bus);

        KubernetesClientFactory clients = Mockito.mock(KubernetesClientFactory.class);
        // Aucun client : la boucle échoue, attend, réessaie — elle reste INSCRITE, c'est ce qu'on observe.
        when(clients.getKubernetesClientFromCache(any())).thenReturn(Mono.empty());
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant admin = new Tenant();
        admin.setId(SharedConstants.ADMIN_TENANT);
        when(tenants.findTenantById(anyString())).thenReturn(Mono.just(admin));
        InfrastructureRepositoryAdapter repository = Mockito.mock(InfrastructureRepositoryAdapter.class);
        when(repository.findInfrastructures(any())).thenAnswer(i -> Flux.fromIterable(this.infrastructures));

        RunEventWatcher watcher = new RunEventWatcher(clients, Mockito.mock(NamespaceUtils.class), tenants, repository,
                Mockito.mock(EventManagerInputPort.class), election, bus, true, 3600, "", true);
        bus.listening(RunEventWatcher.CHANNEL).block(Duration.ofSeconds(10));
        watcher.start();
        this.watchers.add(watcher);
        bus.listening(RunEventWatcher.CHANNEL).block(Duration.ofSeconds(10));
        return new Pod(watcher, election);
    }

    @Test
    @DisplayName("reprise après redémarrage : un run encore en cours sur l'infrastructure d'un LOCATAIRE est de nouveau suivi, sans nouveau run")
    void inFlightRunOnATenantInfrastructureIsWatchedAgain() throws Exception {
        PostgresLeaderElection election = new PostgresLeaderElection("run-watcher", 0x7465737400000058L, db.connections("pod-r-leader"), Duration.ofMillis(200));
        election.start();
        PostgresReplicaBus bus = new PostgresReplicaBus(db.connections("pod-r-bus"), db.newDatabaseClient(), Duration.ofMillis(100));
        bus.start();
        this.opened.add(election);
        this.opened.add(bus);
        KubernetesClientFactory clients = Mockito.mock(KubernetesClientFactory.class);
        when(clients.getKubernetesClientFromCache(any())).thenReturn(Mono.empty());

        Tenant locataire = new Tenant();
        locataire.setId("orch-demo");
        Tenant autre = new Tenant();
        autre.setId("sans-run");
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        when(tenants.findTenants()).thenReturn(Flux.just(locataire, autre));
        when(tenants.findTenantById(anyString())).thenReturn(Mono.empty());
        InfrastructureRepositoryAdapter repository = Mockito.mock(InfrastructureRepositoryAdapter.class);
        when(repository.findInfrastructures(any())).thenReturn(Flux.empty());
        when(repository.findInfrastructureById(eq(locataire), eq("infra-locataire"))).thenReturn(Mono.just(infrastructure("infra-locataire")));
        JobRepositoryAdapter runs = Mockito.mock(JobRepositoryAdapter.class);
        JobRun enCours = new JobRun();
        enCours.setId("run-avant-redemarrage");
        enCours.setInfrastructureId("infra-locataire");
        enCours.setStatus("running");
        RunWithJob ligne = new RunWithJob();
        ligne.setRun(enCours);
        when(runs.findRunsOnInfrastructuresByStatuses(eq(locataire), eq(RunEventWatcher.IN_PROGRESS))).thenReturn(Flux.just(ligne, ligne));
        when(runs.findRunsOnInfrastructuresByStatuses(eq(autre), any())).thenReturn(Flux.empty());

        // scan-platform-infrastructures=false, comme la pile du smoke : seule la reprise peut l'ouvrir.
        RunEventWatcher watcher = new RunEventWatcher(clients, Mockito.mock(NamespaceUtils.class), tenants, repository,
                Mockito.mock(EventManagerInputPort.class), election, bus, true, 3600, "", false);
        watcher.setJobRepositoryAdapter(runs);
        watcher.start();
        this.watchers.add(watcher);

        await("le leader suit l'infrastructure du run en cours", Duration.ofSeconds(10), () -> watcher.watchedInfrastructures().contains("infra-locataire"));
        assertThat(watcher.watchedInfrastructures()).containsExactly("infra-locataire");
    }

    @Test
    @DisplayName("deux répliques : un seul watcher actif ; le leader parti, l'autre reprend les watches")
    void onlyOneActiveWatcherThenFailover() throws Exception {
        this.infrastructures.add(infrastructure("infra-1"));
        Pod a = pod("pod-a");
        Pod b = pod("pod-b");

        await("le leader suit infra-1", Duration.ofSeconds(10), () -> a.watched().contains("infra-1") || b.watched().contains("infra-1"));
        Thread.sleep(800);
        assertThat(a.watched().isEmpty() ^ b.watched().isEmpty()).as("UN SEUL watcher actif").isTrue();
        Pod leader = a.watched().isEmpty() ? b : a;
        Pod other = leader == a ? b : a;
        assertThat(leader.election().isLeader()).isTrue();
        assertThat(other.election().isLeader()).isFalse();

        // Le leader s'arrête (rollout, pod tué) : son verrou tombe, l'autre prend la main.
        leader.election().close();
        await("l'ancien leader a fermé ses watches", Duration.ofSeconds(10), () -> leader.watched().isEmpty());
        await("l'autre réplique suit infra-1", Duration.ofSeconds(10), () -> other.watched().contains("infra-1"));
    }

    @Test
    @DisplayName("un run lancé sur le NON-leader : il n'ouvre rien lui-même, le leader ouvre le watch sans attendre la relecture")
    void ensureWatchedOnTheFollowerReachesTheLeader() throws Exception {
        Pod a = pod("pod-c");
        Pod b = pod("pod-d");
        await("un leader", Duration.ofSeconds(10), () -> a.election().isLeader() || b.election().isLeader());
        Pod leader = a.election().isLeader() ? a : b;
        Pod follower = leader == a ? b : a;
        Thread.sleep(400);
        assertThat(leader.watched()).isEmpty();

        // Une infrastructure créée juste avant le run (relecture périodique : 3600 s ici).
        this.infrastructures.add(infrastructure("infra-neuve"));
        follower.watcher().ensureWatched("infra-neuve", "infra-neuve", new KubernetesTarget());

        await("le leader suit infra-neuve", Duration.ofSeconds(10), () -> leader.watched().contains("infra-neuve"));
        assertThat(follower.watched()).as("le non-leader n'ouvre aucun watch").isEmpty();
    }
}

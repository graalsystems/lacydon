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
 * Audit R3.6: two {@link RunEventWatcher} — two advisory-lock elections, two buses —
 * on the SAME PostgreSQL database, like two pods. ONLY ONE opens watches; when it resigns,
 * the other takes them over; a run launched on the non-leader makes the leader open the watch.
 *
 * <p>Kubernetes is mocked (no client): we observe which infrastructures each replica
 * FOLLOWS, not the events themselves — their translation is tested elsewhere, and their idempotence
 * relies on the {@code event_3_constraint_1} constraint.</p>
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
    void shutDown() throws Exception {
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

    /** A "pod": its election, its bus, its watcher. */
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
        // No client: the loop fails, waits, retries — it stays REGISTERED, which is what we observe.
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
    @DisplayName("resume after restart: a run still in progress on a TENANT's infrastructure is followed again, without a new run")
    void inFlightRunOnATenantInfrastructureIsWatchedAgain() throws Exception {
        PostgresLeaderElection election = new PostgresLeaderElection("run-watcher", 0x7465737400000058L, db.connections("pod-r-leader"), Duration.ofMillis(200));
        election.start();
        PostgresReplicaBus bus = new PostgresReplicaBus(db.connections("pod-r-bus"), db.newDatabaseClient(), Duration.ofMillis(100));
        bus.start();
        this.opened.add(election);
        this.opened.add(bus);
        KubernetesClientFactory clients = Mockito.mock(KubernetesClientFactory.class);
        when(clients.getKubernetesClientFromCache(any())).thenReturn(Mono.empty());

        Tenant tenantRef = new Tenant();
        tenantRef.setId("orch-demo");
        Tenant another = new Tenant();
        another.setId("without-run");
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        when(tenants.findTenants()).thenReturn(Flux.just(tenantRef, another));
        when(tenants.findTenantById(anyString())).thenReturn(Mono.empty());
        InfrastructureRepositoryAdapter repository = Mockito.mock(InfrastructureRepositoryAdapter.class);
        when(repository.findInfrastructures(any())).thenReturn(Flux.empty());
        when(repository.findInfrastructureById(eq(tenantRef), eq("infra-tenant"))).thenReturn(Mono.just(infrastructure("infra-tenant")));
        JobRepositoryAdapter runs = Mockito.mock(JobRepositoryAdapter.class);
        JobRun inProgress = new JobRun();
        inProgress.setId("run-before-redemarrage");
        inProgress.setInfrastructureId("infra-tenant");
        inProgress.setStatus("running");
        RunWithJob line = new RunWithJob();
        line.setRun(inProgress);
        when(runs.findRunsOnInfrastructuresByStatuses(eq(tenantRef), eq(RunEventWatcher.IN_PROGRESS))).thenReturn(Flux.just(line, line));
        when(runs.findRunsOnInfrastructuresByStatuses(eq(another), any())).thenReturn(Flux.empty());

        // scan-platform-infrastructures=false, like the smoke stack: only resumption can open it.
        RunEventWatcher watcher = new RunEventWatcher(clients, Mockito.mock(NamespaceUtils.class), tenants, repository,
                Mockito.mock(EventManagerInputPort.class), election, bus, true, 3600, "", false);
        watcher.setJobRepositoryAdapter(runs);
        watcher.start();
        this.watchers.add(watcher);

        await("the leader follows the infrastructure of the run in progress", Duration.ofSeconds(10), () -> watcher.watchedInfrastructures().contains("infra-tenant"));
        assertThat(watcher.watchedInfrastructures()).containsExactly("infra-tenant");
    }

    @Test
    @DisplayName("two replicas: a single active watcher; once the leader is gone, the other takes over the watches")
    void onlyOneActiveWatcherThenFailover() throws Exception {
        this.infrastructures.add(infrastructure("infra-1"));
        Pod a = pod("pod-a");
        Pod b = pod("pod-b");

        await("the leader follows infra-1", Duration.ofSeconds(10), () -> a.watched().contains("infra-1") || b.watched().contains("infra-1"));
        Thread.sleep(800);
        assertThat(a.watched().isEmpty() ^ b.watched().isEmpty()).as("ONLY ONE active watcher").isTrue();
        Pod leader = a.watched().isEmpty() ? b : a;
        Pod other = leader == a ? b : a;
        assertThat(leader.election().isLeader()).isTrue();
        assertThat(other.election().isLeader()).isFalse();

        // The leader stops (rollout, pod killed): its lock drops, the other takes over.
        leader.election().close();
        await("the former leader closed its watches", Duration.ofSeconds(10), () -> leader.watched().isEmpty());
        await("the other replica follows infra-1", Duration.ofSeconds(10), () -> other.watched().contains("infra-1"));
    }

    @Test
    @DisplayName("a run launched on the NON-leader: it opens nothing itself, the leader opens the watch without waiting for the re-read")
    void ensureWatchedOnTheFollowerReachesTheLeader() throws Exception {
        Pod a = pod("pod-c");
        Pod b = pod("pod-d");
        await("un leader", Duration.ofSeconds(10), () -> a.election().isLeader() || b.election().isLeader());
        Pod leader = a.election().isLeader() ? a : b;
        Pod follower = leader == a ? b : a;
        Thread.sleep(400);
        assertThat(leader.watched()).isEmpty();

        // An infrastructure created just before the run (periodic reread: 3600 s here).
        this.infrastructures.add(infrastructure("infra-new"));
        follower.watcher().ensureWatched("infra-new", "infra-new", new KubernetesTarget());

        await("the leader follows infra-new", Duration.ofSeconds(10), () -> leader.watched().contains("infra-new"));
        assertThat(follower.watched()).as("the non-leader opens no watch").isEmpty();
    }
}

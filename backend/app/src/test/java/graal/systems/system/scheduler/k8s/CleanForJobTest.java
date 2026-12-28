// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.scheduler.k8s;

import graal.systems.common.FreemarkerRenderer;
import graal.systems.common.SharedPublicUrlsUtils;
import graal.systems.core.KubernetesTarget;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.Device;
import graal.systems.system.Infrastructure;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.adapter.IdentityRepositoryAdapter;
import graal.systems.system.port.DataWarehouseManagerInputPort;
import graal.systems.system.port.DeviceManagerInputPort;
import graal.systems.system.port.InfrastructureManagerInputPort;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import graal.systems.system.port.JobManagerInputPort;
import graal.systems.system.port.LibraryManagerInputPort;
import graal.systems.system.port.SecretManagerInputPort;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.FilterWatchListDeletable;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import tools.jackson.databind.ObjectMapper;

/**
 * DELETE /jobs (and /projects): the cleanup of infrastructures and that of devices ran under a
 * {@code Mono.zip} of two {@code Mono<Void>} — zip cancels the other sources as soon as one
 * completes empty. The list of devices, empty, finished first: the Job of a running run was
 * never deleted (measured on dev on 2026-10-02: Job ran to the end after a DELETE 202).
 *
 * <p>2026-11-24: cleanup now targets only the infrastructures and devices where the job's runs ran, in
 * parallel, each bounded — an unreachable infrastructure held {@code DELETE /jobs/{id}} for ~15 min on the local
 * stack (fabric8 exhausts its retries for each of the six types, in series).</p>
 */
class CleanForJobTest {

    /** The bench: targets (id → namespace {@code ns-<id>}), one cleanup per namespace, counted, or that never answers. */
    private final Map<String, AtomicInteger> cleaned = new ConcurrentHashMap<>();
    private final Set<String> hanging = ConcurrentHashMap.newKeySet();
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    /** The programs stopped, {@code namespace[ continuous]}; those a cluster refuses to stop, and those it never answers for. */
    private final List<String> stopped = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Map<String, RuntimeException> stuck = new ConcurrentHashMap<>();
    private final Set<String> mute = ConcurrentHashMap.newKeySet();
    private final List<Infrastructure> infrastructureList = new ArrayList<>();
    private final List<Device> deviceList = new ArrayList<>();
    private final JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
    /**
     * True: the ports return the targets only to the tenant's SYSTEM identity, like a list filtered by the
     * permissions of a caller who does not read them; the identity seen by each read is recorded in
     * {@link #readers}.
     */
    private boolean readableBySystemOnly;
    private final List<String> readers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private KubernetesUtils utils;
    private KubernetesClient client = Mockito.mock(KubernetesClient.class);

    private static KubernetesTarget target(String id) {
        KubernetesTarget target = new KubernetesTarget();
        target.setKubeconfig("base64:" + Base64.getEncoder().encodeToString(id.getBytes(StandardCharsets.UTF_8)));
        target.setNamespace("ns-" + id);
        return target;
    }

    private void infrastructure(String id) {
        Infrastructure infrastructure = new Infrastructure();
        infrastructure.setId(id);
        infrastructure.setName("infra " + id);
        infrastructure.setTarget(target(id));
        this.infrastructureList.add(infrastructure);
        this.cleaned.put("ns-" + id, new AtomicInteger());
    }

    private void device(String id) {
        Device device = new Device();
        device.setId(id);
        device.setName("device " + id);
        device.setTarget(target(id));
        this.deviceList.add(device);
        this.cleaned.put("ns-" + id, new AtomicInteger());
    }

    private static JobRun run(String infrastructureId, String deviceId) {
        JobRun run = new JobRun();
        run.setId("r-" + infrastructureId + "-" + deviceId);
        run.setInfrastructureId(infrastructureId);
        run.setDeviceId(deviceId);
        return run;
    }

    private int cleanedOn(String id) {
        return this.cleaned.get("ns-" + id).get();
    }

    private KubernetesJobSchedulerAdapter scheduler(Duration infrastructureDelay) {
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructures(any())).thenAnswer(i -> readable("infrastructures", i.getArgument(0), this.infrastructureList)
                .delayElements(infrastructureDelay));
        DeviceManagerInputPort devices = Mockito.mock(DeviceManagerInputPort.class);
        when(devices.findAllDevices(any())).thenAnswer(i -> readable("devices", i.getArgument(0), this.deviceList));
        when(infrastructures.findInfrastructureById(any(), anyString())).thenAnswer(i -> readableOne("infrastructure", i.getArgument(0),
                this.infrastructureList, found -> found.getId().equals(i.getArgument(1))));
        when(devices.findDeviceById(any(), anyString())).thenAnswer(i -> readableOne("device", i.getArgument(0),
                this.deviceList, found -> found.getId().equals(i.getArgument(1))));
        KubernetesUtils utils = Mockito.mock(KubernetesUtils.class);
        this.utils = utils;
        org.mockito.stubbing.Answer<Mono<Void>> cleanupAnswer = i -> {
            String namespace = i.getArgument(1);
            if (this.failing.contains(namespace)) {
                return Mono.error(new IllegalStateException("incomplete cleanup in " + namespace + " (jobs, pods)"));
            }
            return this.hanging.contains(namespace) ? Mono.never() : Mono.fromRunnable(() -> this.cleaned.get(namespace).incrementAndGet());
        };
        // The cleanup of a JOB goes through the variant that fails when a type remains; that of a project, through the
        // other.
        when(utils.deleteResourcesWithLabelsOrFail(any(), anyString(), any())).thenAnswer(cleanupAnswer);
        when(utils.deleteAllResourcesWithLabels(any(), anyString(), any())).thenAnswer(cleanupAnswer);
        when(utils.deleteResourcesWithLabels(any(), anyString(), any())).thenAnswer(cleanupAnswer);
        // A RUN: its program first, then the rest through deleteResourcesWithLabels.
        when(utils.deleteProgramWithLabels(any(), anyString(), any(), anyBoolean())).thenAnswer(i -> {
            String namespace = i.getArgument(1);
            if (this.stuck.containsKey(namespace)) {
                return Mono.error(this.stuck.get(namespace));
            }
            return this.mute.contains(namespace) ? Mono.never()
                    : Mono.fromRunnable(() -> this.stopped.add(namespace + (i.<Boolean>getArgument(3) ? " continuous" : "")));
        });
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.getRunNamespace(any(), any())).thenAnswer(i -> ((KubernetesTarget) i.getArgument(1)).getNamespace());
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget t, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(CleanForJobTest.this.client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget t, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(CleanForJobTest.this.client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget t) {
                return Mono.just(Mockito.mock(KubernetesClient.class));
            }
        };
        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                this.jobs, factory, new FreemarkerRenderer(Optional.empty()),
                utils, Mockito.mock(LibraryManagerInputPort.class),
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, devices, Mockito.mock(IdentityRepositoryAdapter.class), Mockito.mock(InstanceTypeManagerInputPort.class),
                namespaces, Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        // The device address policy (ADR 0027): everything allowed here (empty violation), except dedicated test.
        scheduler.setDeviceApiserverPolicy(Mockito.mock(graal.systems.system.domain.DeviceApiserverPolicy.class));
        // K2/K4 review (minor 2): the apiserver at cleanup time (the skew tests set their own).
        scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());
        return scheduler;
    }

    /**
     * The targets as the port returns them to the identity of the Reactor context (see
     * {@link #readableBySystemOnly}).
     */
    private <T> Flux<T> readable(String kind, graal.systems.core.Tenant tenant, List<T> targets) {
        return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .map(c -> c.getAuthentication())
                .map(a -> graal.systems.core.SystemAuthentications.isSystem(a)
                        && a instanceof graal.systems.core.InternalAuthentication internal && tenant.getId().equals(internal.getTenantId())
                        ? "system of " + internal.getTenantId() : String.valueOf(a.getPrincipal()))
                .defaultIfEmpty("anonymous")
                .doOnNext(who -> this.readers.add(kind + ": " + who))
                .flatMapMany(who -> !this.readableBySystemOnly || who.startsWith("system of ") ? Flux.fromIterable(targets) : Flux.empty());
    }

    /** One target: the port refuses whoever does not read it, and names the right. */
    private <T> Mono<T> readableOne(String kind, graal.systems.core.Tenant tenant, List<T> targets, java.util.function.Predicate<T> wanted) {
        return readable(kind, tenant, targets).filter(wanted).next()
                .switchIfEmpty(Mono.error(() -> graal.systems.core.SharedErrorCodes.UNAUTHORIZED.wrapAsException("/" + kind + "/read")));
    }

    /** {@code call} as a person of the organization, not as the system. */
    private static <T> T asClaire(Mono<T> call) {
        graal.systems.core.InternalAuthentication caller = new graal.systems.core.InternalAuthentication(
                TemplateModels.tenant().getId(), graal.systems.core.AuthenticationType.USER, null, "claire", List.of(), false, null);
        return call.contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(caller))
                .block(Duration.ofSeconds(10));
    }

    private static Job job() {
        return TemplateModels.job(TemplateModels.options("bash"));
    }

    @Test
    @DisplayName("DELETE of a job: the infrastructure cleanup happens even when the device list finishes first, empty")
    void infrastructureCleanupIsNotCancelledByAnEmptyDeviceList() {
        infrastructure("infra");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ofMillis(100));

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run("infra", null))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("infra")).as("job cleanup on the infrastructure").isEqualTo(1);

        scheduler.cleanForProject(TemplateModels.tenant(), new graal.systems.system.Project(), List.of(run("infra", null))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("infra")).as("project cleanup on the infrastructure").isEqualTo(2);
    }

    @Test
    @DisplayName("DELETE of a job: only the infrastructures and devices where its runs have run are visited")
    void onlyTheTargetsOfItsRunsAreVisited() {
        infrastructure("a");
        infrastructure("b");
        infrastructure("global-dead");
        device("d1");
        device("d2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run("a", null), run("a", null), run(null, "d2")))
                .block(Duration.ofSeconds(10));

        assertThat(cleanedOn("a")).as("two runs on a: a single cleanup").isEqualTo(1);
        assertThat(cleanedOn("b")).as("no run of the job on b").isZero();
        assertThat(cleanedOn("global-dead")).as("no run of the job on the global infrastructure").isZero();
        assertThat(cleanedOn("d2")).isEqualTo(1);
        assertThat(cleanedOn("d1")).isZero();
    }

    @Test
    @DisplayName("DELETE of a job: infrastructures and devices read under the tenant system identity — a target the caller cannot read is cleaned")
    void targetsTheCallerCannotReadAreStillCleaned() {
        infrastructure("a");
        device("d1");
        device("d2");
        this.readableBySystemOnly = true;
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        graal.systems.core.InternalAuthentication caller = new graal.systems.core.InternalAuthentication(
                TemplateModels.tenant().getId(), graal.systems.core.AuthenticationType.USER, null, "claire", List.of(), false, null);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run("a", null), run(null, "d2")))
                .contextWrite(org.springframework.security.core.context.ReactiveSecurityContextHolder.withAuthentication(caller))
                .block(Duration.ofSeconds(10));

        assertThat(this.readers).as("identity of each read of the targets")
                .containsExactlyInAnyOrder("infrastructures: system of energie-demo", "devices: system of energie-demo");
        assertThat(cleanedOn("a")).as("infrastructure of the run, unreadable by the caller").isEqualTo(1);
        assertThat(cleanedOn("d2")).as("device of the run, unreadable by the caller").isEqualTo(1);
        assertThat(cleanedOn("d1")).as("no run of the job on d1").isZero();
        // The deletion remains bounded to the tenant, project and job.
        Mockito.verify(this.utils, Mockito.times(2)).deleteResourcesWithLabelsOrFail(any(), anyString(), Mockito.eq(Map.of(
                KubernetesUtils.TENANT_ID, TemplateModels.tenant().getId(),
                KubernetesUtils.PROJECT_ID, job().getProjectId(),
                KubernetesUtils.JOB_ID, job().getId())));
    }

    @Test
    @DisplayName("a run cancelled or deleted by somebody who does not read its infrastructure or its device: its pods go")
    void aRunOnATargetTheCallerCannotReadIsCleaned() {
        infrastructure("a");
        infrastructure("b");
        device("d1");
        this.readableBySystemOnly = true;
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        asClaire(scheduler.cleanForRun(TemplateModels.tenant(), job(), run("a", null)));
        asClaire(scheduler.cleanForRun(TemplateModels.tenant(), job(), run(null, "d1")));

        assertThat(this.readers).containsExactly("infrastructure: system of energie-demo", "device: system of energie-demo");
        assertThat(this.stopped).containsExactly("ns-a", "ns-d1");
        assertThat(List.of(cleanedOn("a"), cleanedOn("b"), cleanedOn("d1"))).containsExactly(1, 0, 1);
        // Bounded to the tenant, the project, the job and the run.
        Map<String, String> labels = Map.of(
                KubernetesUtils.TENANT_ID, TemplateModels.tenant().getId(),
                KubernetesUtils.PROJECT_ID, job().getProjectId(),
                KubernetesUtils.JOB_ID, job().getId(),
                KubernetesUtils.RUN_ID, "r-a-null");
        Mockito.verify(this.utils).deleteProgramWithLabels(any(), Mockito.eq("ns-a"), Mockito.eq(labels), Mockito.eq(false));
        Mockito.verify(this.utils).deleteResourcesWithLabels(any(), Mockito.eq("ns-a"), Mockito.eq(labels));
    }

    private static Job continuousJob() {
        Job job = job();
        job.setContinuous(true);
        return job;
    }

    /** The refusal of a cancel whose program could not be stopped: 502, a fixed word, nothing of what the cluster wrote. */
    private static void assertNotStopped(Mono<Void> cancel, String reason) {
        assertThatThrownBy(() -> cancel.block(Duration.ofSeconds(10)))
                .isInstanceOf(graal.systems.core.BadGatewayException.class)
                .hasMessageContaining("was not stopped (" + reason + ")").hasMessageContaining("may still be running")
                .hasMessageNotContaining("10.0.0.7").hasMessageNotContaining("graal-ci")
                .satisfies(e -> assertThat(((graal.systems.core.InternalException) e).getError().getCode()).isEqualTo("RUN_NOT_STOPPED"));
    }

    private static KubernetesClientException refused(int code) {
        return new KubernetesClientException("User \"graal-ci\" cannot delete at https://10.0.0.7:6443", code, null);
    }

    @Test
    @DisplayName("a cancel fails when what holds the program is still there, says why in a fixed word, and leaves the rest around the program")
    void aProgramThatCouldNotBeStoppedFailsTheCancel() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        this.stuck.put("ns-a", refused(403));
        assertNotStopped(scheduler.cleanForRun(TemplateModels.tenant(), job(), run("a", null)), "http_403");
        this.stuck.put("ns-a", new KubernetesClientException("GET https://10.0.0.7:6443", new java.net.ConnectException("refused")));
        assertNotStopped(scheduler.cleanForRun(TemplateModels.tenant(), job(), run("a", null)), "unreachable");
        this.stuck.put("ns-d1", refused(401));
        assertNotStopped(scheduler.cleanForRun(TemplateModels.tenant(), continuousJob(), run(null, "d1")), "http_401");
        assertThat(List.of(cleanedOn("a"), cleanedOn("d1"))).as("the network policies of a program that may go on").containsExactly(0, 0);

        this.stuck.clear();
        scheduler.cleanForRun(TemplateModels.tenant(), continuousJob(), run(null, "d1")).block(Duration.ofSeconds(10));
        assertThat(this.stopped).as("asked again, the cluster answers").containsExactly("ns-d1 continuous");
        assertThat(cleanedOn("d1")).isEqualTo(1);
    }

    @Test
    @DisplayName("a cancel succeeds once the program is stopped: what is left runs nothing, whether the cluster refuses it or no longer answers")
    void whatRunsNothingDoesNotFailTheCancel() {
        infrastructure("a");
        infrastructure("b");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.leftoversTimeout = Duration.ofMillis(300);
        this.failing.add("ns-a");
        this.hanging.add("ns-b");

        scheduler.cleanForRun(TemplateModels.tenant(), job(), run("a", null)).block(Duration.ofSeconds(10));
        scheduler.cleanForRun(TemplateModels.tenant(), job(), run("b", null)).block(Duration.ofSeconds(10));

        assertThat(this.stopped).containsExactly("ns-a", "ns-b");
    }

    @Test
    @DisplayName("a cancel does not wait for a silent cluster, nor for a device whose address is no longer allowed")
    void aCancelIsBoundedAndSaysThatNobodyAnswered() {
        infrastructure("mute");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.jobCleanupTimeout = Duration.ofSeconds(1);
        this.mute.add("ns-mute");
        assertNotStopped(scheduler.cleanForRun(TemplateModels.tenant(), job(), run("mute", null)), "no answer within 1 s");

        graal.systems.system.domain.DeviceApiserverPolicy policy = Mockito.mock(graal.systems.system.domain.DeviceApiserverPolicy.class);
        when(policy.violation(any())).thenReturn(Optional.of("10.0.0.7 is not in the allowlist"));
        scheduler.setDeviceApiserverPolicy(policy);
        assertNotStopped(scheduler.cleanForRun(TemplateModels.tenant(), job(), run(null, "d1")), "server_not_allowed");
        assertThat(this.stopped).as("the device is not reached").isEmpty();
    }

    @Test
    @DisplayName("the log and the status of a run are read where it is, for somebody who does not read the infrastructure")
    void theLogAndTheStatusOfARunOnATargetTheCallerCannotRead() {
        infrastructure("a");
        this.readableBySystemOnly = true;
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient cluster = server.createClient()) {
            JobRun run = run("a", null);
            io.fabric8.kubernetes.api.model.batch.v1.Job program = new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder()
                    .withNewMetadata().withName(graal.systems.core.Utils.sig40("job-" + job().getId() + "-" + run.getId()) + "-job").withNamespace("ns-a").endMetadata()
                    .withNewStatus().withActive(1).endStatus().build();
            cluster.batch().v1().jobs().inNamespace("ns-a").resource(program).create();
            cluster.batch().v1().jobs().inNamespace("ns-a").resource(program).updateStatus();
            this.client = cluster;
            KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

            assertThat(asClaire(scheduler.getLogs(TemplateModels.tenant(), job(), run, null)).getLogs()).isEmpty();
            assertThat(asClaire(scheduler.findRemoteStatusByJobAndRun(TemplateModels.tenant(), job(), run))).isEqualTo("running");

            assertThat(this.readers).containsExactly("infrastructure: system of energie-demo", "infrastructure: system of energie-demo");
        } finally {
            server.destroy();
        }
    }

    @Test
    @DisplayName("DELETE of a job without a run: nothing to delete in Kubernetes, no target visited")
    void aJobWithoutRunsTouchesNoTarget() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of()).block(Duration.ofSeconds(10));

        assertThat(cleanedOn("a")).isZero();
        assertThat(cleanedOn("d1")).isZero();
    }

    @Test
    @DisplayName("a run without infrastructure or device (old, never placed): all targets are swept, as before")
    void aRunWithoutTargetKeepsTheSweepOfEveryTarget() {
        infrastructure("a");
        infrastructure("b");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run(null, null))).block(Duration.ofSeconds(10));

        assertThat(List.of(cleanedOn("a"), cleanedOn("b"), cleanedOn("d1"))).containsExactly(1, 1, 1);
    }

    @Test
    @DisplayName("an unreachable infrastructure does not prevent the deletion: one bound per target, in parallel, the others cleaned")
    void anUnreachableInfrastructureIsBoundedAndDoesNotBlockTheOthers() {
        infrastructure("a");
        infrastructure("unreachable");
        infrastructure("unreachable-2");
        this.hanging.add("ns-unreachable");
        this.hanging.add("ns-unreachable-2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.jobCleanupTimeout = Duration.ofSeconds(3);

        long t0 = System.nanoTime();
        scheduler.cleanForJob(TemplateModels.tenant(), job(),
                        List.of(run("a", null), run("unreachable", null), run("unreachable-2", null)))
                .block(Duration.ofSeconds(10));
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(cleanedOn("a")).isEqualTo(1);
        // In PARALLEL: two silent targets cost one bound (3 s), not two (6 s), on a busy machine too; and the error does not
        // propagate (the job goes).
        assertThat(ms).as("cleanup duration (ms)").isBetween(2_950L, 5_900L);
        assertThat(KubernetesJobSchedulerAdapter.JOB_CLEANUP_TIMEOUT).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("cleanup abandoned at its timeout: the thread blocked in fabric8 is interrupted, the following types are not attempted")
    @SuppressWarnings({"rawtypes", "unchecked"})
    void anAbandonedCleanupStopsBeforeTheNextKinds() throws Exception {
        KubernetesClient client = Mockito.mock(KubernetesClient.class, Mockito.RETURNS_DEEP_STUBS);
        MixedOperation jobs = Mockito.mock(MixedOperation.class);
        NonNamespaceOperation inNamespace = Mockito.mock(NonNamespaceOperation.class);
        FilterWatchListDeletable labelled = Mockito.mock(FilterWatchListDeletable.class);
        when(client.batch().v1().jobs()).thenReturn(jobs);
        when(jobs.inNamespace("graal-run")).thenReturn(inNamespace);
        when(inNamespace.withLabels(Map.of(KubernetesUtils.JOB_ID, "j"))).thenReturn(labelled);
        CountDownLatch inFabric8 = new CountDownLatch(1);
        AtomicInteger interrupted = new AtomicInteger();
        when(labelled.list()).thenAnswer(i -> {
            inFabric8.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                // what fabric8 does: the interrupt restored, a KubernetesClientException thrown
                Thread.currentThread().interrupt();
                interrupted.incrementAndGet();
                throw new KubernetesClientException("interrupted", e);
            }
            return null;
        });

        Mono<Void> cleanup = new KubernetesUtils().deleteResourcesWithLabels(client, "graal-run", Map.of(KubernetesUtils.JOB_ID, "j"))
                .timeout(Duration.ofMillis(300));
        assertThatThrownBy(() -> cleanup.block(Duration.ofSeconds(5))).hasCauseInstanceOf(TimeoutException.class);
        assertThat(inFabric8.await(1, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(500);

        assertThat(interrupted).as("the blocked thread was interrupted").hasValue(1);
        Mockito.verify(client, Mockito.never()).apps();
        Mockito.verify(client, Mockito.never()).services();
        Mockito.verify(client, Mockito.never()).pods();
    }

    @Test
    @DisplayName("clean-tenant: deletes the objects of a vanished job; a silent target is bounded and skipped")
    void cleanTenantRemovesTheObjectsOfADeletedJobAndSkipsAMuteTarget() {
        infrastructure("a");
        infrastructure("mute");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.targetCleanupTimeout = Duration.ofMillis(500);
        when(this.utils.findResourcesWithLabels(any(), anyString(), Mockito.eq("energie-demo"))).thenAnswer(i -> "ns-mute".equals(i.getArgument(1))
                ? Flux.never() : Flux.just(new KubernetesUtils.RunObject("ns-a", "job-deleted", "run-1", java.time.Instant.now().minus(Duration.ofHours(2)))));
        when(this.jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.empty());
        when(this.utils.deleteResourcesWithLabels(any(), anyString(), any())).thenAnswer(i -> Mono.fromRunnable(
                () -> this.cleaned.get((String) i.getArgument(1)).incrementAndGet()));

        long t0 = System.nanoTime();
        scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(10));
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(cleanedOn("a")).as("objects of the vanished job deleted").isEqualTo(1);
        assertThat(cleanedOn("mute")).isZero();
        assertThat(ms).as("duration (ms)").isLessThan(2_000L);
        Mockito.verify(this.utils).deleteResourcesWithLabels(any(), Mockito.eq("ns-a"),
                Mockito.eq(Map.of(KubernetesUtils.TENANT_ID, "energie-demo", KubernetesUtils.JOB_ID, "job-deleted")));
    }

    @Test
    @DisplayName("DELETE of a job: an infrastructure or device of its runs not found for the tenant is named in the log (objects possibly left behind)")
    void anUnmatchedTargetOfItsRunsIsNamed() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            Job job = job();
            scheduler.cleanForJob(TemplateModels.tenant(), job, List.of(run("a", null), run("infra-retiree", null), run(null, "device-retire")))
                    .block(Duration.ofSeconds(10));
            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(cleanedOn("d1")).isZero();
            assertThat(lines.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Cleanup of job " + job.getId(), "infrastructure", "[infra-retiree]", "possibly left"))
                    .anySatisfy(m -> assertThat(m).contains("Cleanup of job " + job.getId(), "device", "[device-retire]", "possibly left"))
                    .noneSatisfy(m -> assertThat(m).contains("[a]"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    /** An object of the bench's shared namespace (a CRUD simulated apiserver), with its labels. */
    private static void object(KubernetesClient client, String kind, String name, Map<String, String> labels) {
        io.fabric8.kubernetes.api.model.ObjectMeta meta = new io.fabric8.kubernetes.api.model.ObjectMetaBuilder()
                .withName(name).withNamespace(SHARED).withLabels(labels).build();
        switch (kind) {
            case "configmap" -> client.configMaps().inNamespace(SHARED).resource(
                    new io.fabric8.kubernetes.api.model.ConfigMapBuilder().withMetadata(meta).build()).create();
            case "job" -> client.batch().v1().jobs().inNamespace(SHARED).resource(
                    new io.fabric8.kubernetes.api.model.batch.v1.JobBuilder().withMetadata(meta).build()).create();
            case "pod" -> client.pods().inNamespace(SHARED).resource(
                    new io.fabric8.kubernetes.api.model.PodBuilder().withMetadata(meta).build()).create();
            default -> throw new IllegalArgumentException(kind);
        }
    }

    private static List<String> names(KubernetesClient client) {
        List<String> names = new ArrayList<>();
        client.configMaps().inNamespace(SHARED).list().getItems().forEach(o -> names.add("configmap/" + o.getMetadata().getName()));
        client.batch().v1().jobs().inNamespace(SHARED).list().getItems().forEach(o -> names.add("job/" + o.getMetadata().getName()));
        client.pods().inNamespace(SHARED).list().getItems().forEach(o -> names.add("pod/" + o.getMetadata().getName()));
        return names;
    }

    private static final String SHARED = "graal-run";

    /**
     * Security review of 2026-11-25 (BLOCKING): on a global infrastructure, the runs' namespace is SHARED.
     * {@code clean-tenant} listed every object carrying {@code job_id}/{@code run_id}, with no tenant filter, and
     * deleted by {@code job_id} ALONE every job unknown to tenant X: Y's running runs were killed.
     * Here against a simulated apiserver (CRUD), with the REAL {@link KubernetesUtils}: Y's objects — even the one
     * carrying the {@code job_id} of a vanished job of X —, and an object without {@code tenant_id}, remain intact.
     */
    @Test
    @DisplayName("clean-tenant on a shared namespace: the objects of ANOTHER tenant stay; those of the tenant without a job in the database go")
    void cleanTenantNeverTouchesAnotherTenantsObjectsInASharedNamespace() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = new io.fabric8.kubernetes.client.server.mock.KubernetesMockServer(
                new io.fabric8.mockwebserver.Context(), new io.fabric8.mockwebserver.MockWebServer(), new java.util.HashMap<>(),
                new io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher(), false);
        server.init();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            String t = KubernetesUtils.TENANT_ID;
            String p = KubernetesUtils.PROJECT_ID;
            String j = KubernetesUtils.JOB_ID;
            String r = KubernetesUtils.RUN_ID;
            for (String kind : List.of("configmap", "job", "pod")) {
                // X: a job deleted from the database (its objects go), a known job with a known run and a vanished run.
                object(client, kind, "x-job-disparu", Map.of(t, x, p, "p-x", j, "job-disparu", r, "r-x1"));
                object(client, kind, "x-run-alive", Map.of(t, x, p, "p-x", j, "job-x", r, "run-x-alive"));
                object(client, kind, "x-run-disparu", Map.of(t, x, p, "p-x", j, "job-x", r, "run-x-disparu"));
                // Y: a RUNNING run, unknown to X, and an object carrying the job_id of X's vanished job (collision).
                object(client, kind, "y-running", Map.of(t, "tenant-y", p, "p-y", j, "job-y", r, "r-y1"));
                object(client, kind, "y-collision", Map.of(t, "tenant-y", p, "p-y", j, "job-disparu", r, "r-y2"));
                // Without tenant_id (from before the tenant labels): never listed, never deleted.
                object(client, kind, "without-tenant", Map.of(j, "job-anonymous", r, "r-z"));
            }

            Infrastructure global = new Infrastructure();
            global.setId("global");
            global.setName("infrastructure global");
            KubernetesTarget target = target("global");
            target.setNamespace(SHARED);
            global.setTarget(target);
            InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
            when(infrastructures.findInfrastructures(any())).thenReturn(Flux.just(global));
            DeviceManagerInputPort devices = Mockito.mock(DeviceManagerInputPort.class);
            when(devices.findAllDevices(any())).thenReturn(Flux.empty());
            NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
            when(namespaces.getRunNamespace(any(), any())).thenReturn(SHARED);
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            JobRun alive = new JobRun();
            alive.setId("run-x-alive");
            // The repository is bounded to tenant X: it only knows job-x.
            when(this.jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.empty());
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.just(alive));
            KubernetesClientFactory factory = new KubernetesClientFactory() {
                @Override
                public <T> Mono<T> usingKubeClientWhen(KubernetesTarget ignored, Function<KubernetesClient, Mono<T>> toExecute) {
                    return Mono.defer(() -> toExecute.apply(client));
                }

                @Override
                public <T> Mono<T> usingKubeClient(KubernetesTarget ignored, Function<KubernetesClient, T> toExecute) {
                    return Mono.fromCallable(() -> toExecute.apply(client));
                }

                @Override
                public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget ignored) {
                    return Mono.just(client);
                }
            };
            KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                    this.jobs, factory, new FreemarkerRenderer(Optional.empty()),
                    new KubernetesUtils(), Mockito.mock(LibraryManagerInputPort.class),
                    Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                    infrastructures, devices, Mockito.mock(IdentityRepositoryAdapter.class), Mockito.mock(InstanceTypeManagerInputPort.class),
                    namespaces, Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
            scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
            // The apiserver dates objects from their creation: two hours later, they are past the cleanup's minimum age.
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());

            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));

            assertThat(names(client)).as("remaining objects of the shared namespace").containsExactlyInAnyOrder(
                    "configmap/x-run-alive", "job/x-run-alive", "pod/x-run-alive",
                    "configmap/y-running", "job/y-running", "pod/y-running",
                    "configmap/y-collision", "job/y-collision", "pod/y-collision",
                    "configmap/without-tenant", "job/without-tenant", "pod/without-tenant");
            // The repository is only queried for X's jobs, never for another tenant's.
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), Mockito.eq("job-y"));
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), Mockito.eq("job-anonymous"));
        } finally {
            server.destroy();
        }
    }

    @Test
    @DisplayName("a type not deleted (apiserver answering with an error): the job goes, the objects left behind are named in the log")
    void aFailedKindIsNamedAndDoesNotBlockTheDeletion() {
        infrastructure("a");
        infrastructure("in-error");
        this.failing.add("ns-in-error");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            Job job = job();
            scheduler.cleanForJob(TemplateModels.tenant(), job, List.of(run("a", null), run("in-error", null)))
                    .block(Duration.ofSeconds(10));
            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(lines.list).map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Job " + job.getId(), "Kubernetes objects LEFT", "in-error",
                            "namespace ns-in-error", "job_id=" + job.getId(), "incomplete cleanup", "clean-tenant"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    private static graal.systems.system.Project project() {
        graal.systems.system.Project project = new graal.systems.system.Project();
        project.setId("p-deleted");
        project.setName("project deleted");
        return project;
    }

    /**
     * 2026-11-25: {@code DELETE /projects/{id}} visited ALL the tenant's targets, with no bound — more than 900 s on
     * the local stack (infrastructures with an expired token). Like a job since #926: the targets of the project's
     * runs, in parallel, each bounded; a silent target is named in the log and the project goes anyway.
     */
    @Test
    @DisplayName("DELETE of a project: targets of its runs only, in parallel, a silent target bounded and named in the log; labels tenant_id + project_id")
    void aProjectCleanupIsBoundedAndOnlyVisitsTheTargetsOfItsRuns() {
        infrastructure("a");
        infrastructure("mute");
        infrastructure("mute-2");
        infrastructure("without-run");
        device("d1");
        this.hanging.add("ns-mute");
        this.hanging.add("ns-mute-2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.jobCleanupTimeout = Duration.ofSeconds(1);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines = new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            long t0 = System.nanoTime();
            scheduler.cleanForProject(TemplateModels.tenant(), project(),
                    List.of(run("a", null), run("mute", null), run("mute-2", null), run("a", null))).block(Duration.ofSeconds(10));
            long ms = (System.nanoTime() - t0) / 1_000_000;

            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(cleanedOn("without-run")).as("no run of the project on this infrastructure").isZero();
            assertThat(cleanedOn("d1")).as("no run of the project on this device").isZero();
            assertThat(ms).as("two silent targets cost ONE bound (ms)").isBetween(950L, 1_900L);
            Mockito.verify(this.utils, Mockito.times(3)).deleteResourcesWithLabelsOrFail(any(), anyString(), Mockito.eq(Map.of(
                    KubernetesUtils.TENANT_ID, TemplateModels.tenant().getId(), KubernetesUtils.PROJECT_ID, "p-deleted")));
            Mockito.verify(this.utils, Mockito.never()).deleteAllResourcesWithLabels(any(), anyString(), any());
            assertThat(lines.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Project p-deleted", "Kubernetes objects LEFT", "mute", "namespace ns-mute",
                            "tenant_id=energie-demo, project_id=p-deleted", "no response within 1 s", "clean-tenant"))
                    .anySatisfy(m -> assertThat(m).contains("Project p-deleted", "mute-2"));
        } finally {
            logger.detachAppender(lines);
        }
    }

    @Test
    @DisplayName("DELETE of a project without a run: no target visited; a run never placed: all targets, bounded")
    void aProjectWithoutRunsTouchesNoTargetAndAnUnplacedRunSweepsThemAll() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForProject(TemplateModels.tenant(), project(), List.of()).block(Duration.ofSeconds(10));
        assertThat(List.of(cleanedOn("a"), cleanedOn("d1"))).containsExactly(0, 0);

        scheduler.cleanForProject(TemplateModels.tenant(), project(), List.of(run(null, null))).block(Duration.ofSeconds(10));
        assertThat(List.of(cleanedOn("a"), cleanedOn("d1"))).containsExactly(1, 1);
    }

    /**
     * The cleanup of a project on a SHARED namespace (global infrastructure), against a simulated apiserver (CRUD)
     * and the REAL {@link KubernetesUtils}: only the objects of the tenant AND of the project go; those of another
     * tenant with the same {@code project_id}, of another project of the tenant and without {@code tenant_id} stay.
     */
    @Test
    @DisplayName("DELETE of a project on a shared namespace: the objects of ANOTHER tenant (same project_id) and of another project stay")
    void aProjectCleanupNeverTouchesAnotherTenantsObjects() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = new io.fabric8.kubernetes.client.server.mock.KubernetesMockServer(
                new io.fabric8.mockwebserver.Context(), new io.fabric8.mockwebserver.MockWebServer(), new java.util.HashMap<>(),
                new io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher(), false);
        server.init();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            String t = KubernetesUtils.TENANT_ID;
            String p = KubernetesUtils.PROJECT_ID;
            String j = KubernetesUtils.JOB_ID;
            String r = KubernetesUtils.RUN_ID;
            for (String kind : List.of("configmap", "job", "pod")) {
                object(client, kind, "x-project-deleted", Map.of(t, x, p, "p-deleted", j, "job-1", r, "r-1"));
                object(client, kind, "x-other-project", Map.of(t, x, p, "p-other", j, "job-2", r, "r-2"));
                object(client, kind, "y-meme-project-id", Map.of(t, "tenant-y", p, "p-deleted", j, "job-y", r, "r-y"));
                object(client, kind, "without-tenant", Map.of(p, "p-deleted", j, "job-z", r, "r-z"));
            }
            Infrastructure global = new Infrastructure();
            global.setId("global");
            global.setName("infrastructure global");
            KubernetesTarget target = target("global");
            target.setNamespace(SHARED);
            global.setTarget(target);
            InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
            when(infrastructures.findInfrastructures(any())).thenReturn(Flux.just(global));
            DeviceManagerInputPort devices = Mockito.mock(DeviceManagerInputPort.class);
            when(devices.findAllDevices(any())).thenReturn(Flux.empty());
            NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
            when(namespaces.getRunNamespace(any(), any())).thenReturn(SHARED);
            KubernetesClientFactory factory = new KubernetesClientFactory() {
                @Override
                public <T> Mono<T> usingKubeClientWhen(KubernetesTarget ignored, Function<KubernetesClient, Mono<T>> toExecute) {
                    return Mono.defer(() -> toExecute.apply(client));
                }

                @Override
                public <T> Mono<T> usingKubeClient(KubernetesTarget ignored, Function<KubernetesClient, T> toExecute) {
                    return Mono.fromCallable(() -> toExecute.apply(client));
                }

                @Override
                public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget ignored) {
                    return Mono.just(client);
                }
            };
            KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                    this.jobs, factory, new FreemarkerRenderer(Optional.empty()),
                    new KubernetesUtils(), Mockito.mock(LibraryManagerInputPort.class),
                    Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                    infrastructures, devices, Mockito.mock(IdentityRepositoryAdapter.class), Mockito.mock(InstanceTypeManagerInputPort.class),
                    namespaces, Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
            scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());

            scheduler.cleanForProject(TemplateModels.tenant(), project(), List.of(run("global", null))).block(Duration.ofSeconds(30));

            assertThat(names(client)).as("remaining objects of the shared namespace").containsExactlyInAnyOrder(
                    "configmap/x-other-project", "job/x-other-project", "pod/x-other-project",
                    "configmap/y-meme-project-id", "job/y-meme-project-id", "pod/y-meme-project-id",
                    "configmap/without-tenant", "job/without-tenant", "pod/without-tenant");
        } finally {
            server.destroy();
        }
    }

    /**
     * The adapter against the simulated apiserver {@code client}: a global infrastructure (shared namespace),
     * without a device.
     */
    private KubernetesJobSchedulerAdapter crudScheduler(KubernetesClient client) {
        Infrastructure global = new Infrastructure();
        global.setId("global");
        global.setName("infrastructure global");
        KubernetesTarget target = target("global");
        target.setNamespace(SHARED);
        global.setTarget(target);
        InfrastructureManagerInputPort infrastructures = Mockito.mock(InfrastructureManagerInputPort.class);
        when(infrastructures.findInfrastructures(any())).thenReturn(Flux.just(global));
        DeviceManagerInputPort deviceManager = Mockito.mock(DeviceManagerInputPort.class);
        when(deviceManager.findAllDevices(any())).thenReturn(Flux.empty());
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.getRunNamespace(any(), any())).thenReturn(SHARED);
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget ignored, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(client));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget ignored, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(client));
            }

            @Override
            public Mono<KubernetesClient> getKubernetesClientFromCache(KubernetesTarget ignored) {
                return Mono.just(client);
            }
        };
        KubernetesJobSchedulerAdapter scheduler = new KubernetesJobSchedulerAdapter(
                this.jobs, factory, new FreemarkerRenderer(Optional.empty()),
                new KubernetesUtils(), Mockito.mock(LibraryManagerInputPort.class),
                Mockito.mock(SecretManagerInputPort.class), Mockito.mock(DataWarehouseManagerInputPort.class),
                infrastructures, deviceManager, Mockito.mock(IdentityRepositoryAdapter.class), Mockito.mock(InstanceTypeManagerInputPort.class),
                namespaces, Mockito.mock(SharedPublicUrlsUtils.class), Mockito.mock(NetworkUtils.class), new ObjectMapper());
        scheduler.setRuntimeImageResolver(TestRuntimeImages.resolver());
        // K2/K4 review (minor 2): the simulated apiserver's time follows the cleanup clock, except in the skew test.
        scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());
        return scheduler;
    }

    private static io.fabric8.kubernetes.client.server.mock.KubernetesMockServer crudServer() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = new io.fabric8.kubernetes.client.server.mock.KubernetesMockServer(
                new io.fabric8.mockwebserver.Context(), new io.fabric8.mockwebserver.MockWebServer(), new java.util.HashMap<>(),
                new io.fabric8.kubernetes.client.server.mock.KubernetesCrudDispatcher(), false);
        server.init();
        return server;
    }

    /**
     * Security review of K4 (2026-11-25, MAJOR): a run's row is written in the SAME transaction as the creation of
     * its objects, and is only visible at commit. A cleanup pass within that window saw the run as "unknown" and
     * deleted the Job, the ConfigMaps and the pods of a run that was starting. Objects younger than
     * {@code graal.system.orphan-sweep.min-age} (PT1H, floor 15 min) are now ignored — by {@code clean-tenant}
     * as by the periodic sweep. The simulated apiserver dates each object from its creation, like a real one: the age
     * is set by the cleanup clock.
     */
    @Test
    @DisplayName("cleanup: a RECENT object whose run (or job) is not yet committed stays; old and still unknown, it goes; floor of 15 min")
    void recentObjectsOfARunNotYetCommittedAreNeverDeleted() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            String t = KubernetesUtils.TENANT_ID;
            String p = KubernetesUtils.PROJECT_ID;
            String j = KubernetesUtils.JOB_ID;
            String r = KubernetesUtils.RUN_ID;
            for (String kind : List.of("configmap", "job", "pod")) {
                // The run that is starting: objects created just now, row not yet committed (known job, unknown run).
                object(client, kind, "run-starting", Map.of(t, x, p, "p-x", j, "job-x", r, "run-new"));
                // A job created in the same transaction as its first run: unknown in the database too.
                object(client, kind, "job-starting", Map.of(t, x, p, "p-x", j, "job-new", r, "run-of-the-new-job"));
            }
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            when(this.jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.empty());
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.empty());
            KubernetesJobSchedulerAdapter scheduler = crudScheduler(client);
            List<String> all = List.of("configmap/run-starting", "job/run-starting", "pod/run-starting",
                    "configmap/job-starting", "job/job-starting", "pod/job-starting");

            // Just now (default PT1H): nothing goes, the repository is not even queried.
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("objects less than one hour old").containsExactlyInAnyOrderElementsOf(all);
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), anyString());

            // Setting too low (PT1S): raised to the 15 min floor; 5 min old objects stay.
            scheduler.orphanMinAge = Duration.ofSeconds(1);
            assertThat(scheduler.effectiveOrphanMinAge()).isEqualTo(Duration.ofMinutes(15));
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofMinutes(5));
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("5-minute objects, 15-minute floor").containsExactlyInAnyOrderElementsOf(all);

            // Two hours later, run and job still unknown: real orphans, they go.
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("two-hour orphans").isEmpty();
        } finally {
            server.destroy();
        }
    }

    /**
     * The second guard of the PERIODIC sweep (security review of K4): a candidate is only deleted if the leader's
     * memory already saw it unknown at the previous pass. {@code confirmed} false: nothing goes, the key is submitted.
     */
    @Test
    @DisplayName("cleanup: an old orphan that the leader's memory does not confirm stays; confirmed on the next pass, it goes")
    void anUnconfirmedCandidateStays() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            for (String kind : List.of("configmap", "job", "pod")) {
                object(client, kind, "run-orphan", Map.of(KubernetesUtils.TENANT_ID, x, KubernetesUtils.PROJECT_ID, "p-x",
                        KubernetesUtils.JOB_ID, "job-x", KubernetesUtils.RUN_ID, "run-orphan"));
            }
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.empty());
            KubernetesJobSchedulerAdapter scheduler = crudScheduler(client);
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            List<String> submitted = new java.util.concurrent.CopyOnWriteArrayList<>();

            scheduler.cleanTarget(TemplateModels.tenant(), key -> submitted.add(key) && false).block(Duration.ofSeconds(30));
            assertThat(names(client)).hasSize(3);
            assertThat(submitted).containsExactly(x + "/" + SHARED + "/job-x/run-orphan");

            scheduler.cleanTarget(TemplateModels.tenant(), submitted::contains).block(Duration.ofSeconds(30));
            assertThat(names(client)).isEmpty();
        } finally {
            server.destroy();
        }
    }

    /**
     * Security review of K2/K4 (2026-11-25, minor 2): an object's age is also measured by the clock of the APISERVER
     * that set its {@code creationTimestamp}. A device apiserver two hours behind graal-api made
     * the objects of a starting run pass for two-hour-old orphans.
     */
    @Test
    @DisplayName("cleanup: apiserver 2 h behind graal-api → the objects of a starting run stay; unreadable apiserver time → target skipped")
    void anApiserverBehindGraalApiNeverMakesARunningRunAnOrphan() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            for (String kind : List.of("configmap", "job", "pod")) {
                object(client, kind, "run-starting", Map.of(KubernetesUtils.TENANT_ID, x, KubernetesUtils.PROJECT_ID, "p-x",
                        KubernetesUtils.JOB_ID, "job-x", KubernetesUtils.RUN_ID, "run-new"));
            }
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.empty());
            KubernetesJobSchedulerAdapter scheduler = crudScheduler(client);
            // graal-api is two hours ahead of the apiserver (the simulated apiserver dates objects with the real time).
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.apiserverClock = c -> Optional.of(java.time.Instant.now());

            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("objects of a run being created, apiserver behind").hasSize(3);
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), anyString());

            // Apiserver time unreadable: the target is skipped, nothing goes, even old for graal-api.
            scheduler.apiserverClock = c -> Optional.empty();
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).hasSize(3);

            // Both clocks agree, two hours later: real orphans, they go.
            scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).isEmpty();
        } finally {
            server.destroy();
        }
        // The instant retained: the earlier of the two; without the apiserver's time, refusal.
        java.time.Instant t = java.time.Instant.parse("2026-11-25T12:00:00Z");
        assertThat(KubernetesJobSchedulerAdapter.orphanNow(t, Optional.of(t.minus(Duration.ofHours(2))), Duration.ofHours(1), "t"))
                .isEqualTo(t.minus(Duration.ofHours(2)));
        assertThat(KubernetesJobSchedulerAdapter.orphanNow(t, Optional.of(t.plus(Duration.ofHours(2))), Duration.ofHours(1), "t")).isEqualTo(t);
        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.orphanNow(t, Optional.empty(), Duration.ofHours(1), "t"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("apiserver time: the Date header of GET /version (even on a refusal); apiserver unreachable → empty")
    void apiserverTimeIsTheDateHeaderOfItsVersionResponse() throws Exception {
        com.sun.net.httpserver.HttpServer http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> path = new java.util.concurrent.atomic.AtomicReference<>();
        // The JDK HTTP server sets the Date header itself (its time) on every response, refusals included.
        http.createContext("/", exchange -> {
            path.set(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(403, -1);
            exchange.close();
        });
        http.start();
        int port = http.getAddress().getPort();
        try (KubernetesClient client = new io.fabric8.kubernetes.client.KubernetesClientBuilder().withConfig(
                new io.fabric8.kubernetes.client.ConfigBuilder().withMasterUrl("http://127.0.0.1:" + port).withRequestRetryBackoffLimit(0).build()).build()) {
            java.time.Instant before = java.time.Instant.now().minusSeconds(2);
            Optional<java.time.Instant> read = KubernetesUtils.apiserverTime(client);
            assertThat(read).isPresent();
            assertThat(read.get()).isBetween(before, java.time.Instant.now().plusSeconds(2));
            assertThat(path.get()).isEqualTo("/version");
            assertThat(KubernetesUtils.httpDate("Wed, 25 Nov 2026 10:00:00 GMT")).isEqualTo(java.time.Instant.parse("2026-11-25T10:00:00Z"));
            assertThat(KubernetesUtils.httpDate("hier")).isNull();
        } finally {
            http.stop(0);
        }
        try (KubernetesClient client = new io.fabric8.kubernetes.client.KubernetesClientBuilder().withConfig(
                new io.fabric8.kubernetes.client.ConfigBuilder().withMasterUrl("http://127.0.0.1:" + port).withRequestRetryBackoffLimit(0).build()).build()) {
            assertThat(KubernetesUtils.apiserverTime(client)).isEmpty();
        }
    }

    @Test
    @DisplayName("cleanup: an object of unknown age (creationTimestamp absent or unreadable) is held to be recent")
    void anObjectOfUnknownAgeIsTreatedAsRecent() {
        io.fabric8.kubernetes.api.model.ConfigMap without = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("a").endMetadata().build();
        io.fabric8.kubernetes.api.model.ConfigMap unreadable = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("b").withCreationTimestamp("hier").endMetadata().build();
        io.fabric8.kubernetes.api.model.ConfigMap date = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("c").withCreationTimestamp("2026-11-25T08:00:00Z").endMetadata().build();
        java.time.Instant now = java.time.Instant.parse("2026-11-25T12:00:00Z");
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", null).youngerThan(Duration.ofHours(1), now)).isTrue();
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", java.time.Instant.parse("2026-11-25T11:30:00Z")).youngerThan(Duration.ofHours(1), now)).isTrue();
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", java.time.Instant.parse("2026-11-25T10:30:00Z")).youngerThan(Duration.ofHours(1), now)).isFalse();
        assertThat(KubernetesUtils.creationTimestamp(without)).isNull();
        assertThat(KubernetesUtils.creationTimestamp(unreadable)).isNull();
        assertThat(KubernetesUtils.creationTimestamp(date)).isEqualTo(java.time.Instant.parse("2026-11-25T08:00:00Z"));
    }

    @Test
    @DisplayName("cleanup: a device whose apiserver is no longer allowed (ADR 0027 policy replayed) is not contacted — clean-tenant and DELETE of a job")
    void aDeviceWhoseApiserverIsNoLongerAllowedIsNotContacted() {
        device("permis");
        device("refuse");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        graal.systems.system.domain.DeviceApiserverPolicy policy = Mockito.mock(graal.systems.system.domain.DeviceApiserverPolicy.class);
        String refused = target("refuse").getKubeconfig();
        when(policy.violation(anyString())).thenAnswer(i -> refused.equals(i.getArgument(0))
                ? Optional.of("server not in graal.devices.allowed-apiserver-cidrs") : Optional.empty());
        scheduler.setDeviceApiserverPolicy(policy);
        when(this.utils.findResourcesWithLabels(any(), anyString(), anyString())).thenReturn(Flux.empty());

        scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(10));
        Mockito.verify(this.utils).findResourcesWithLabels(any(), Mockito.eq("ns-permis"), anyString());
        Mockito.verify(this.utils, Mockito.never()).findResourcesWithLabels(any(), Mockito.eq("ns-refuse"), anyString());

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run(null, "permis"), run(null, "refuse"))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("permis")).isEqualTo(1);
        assertThat(cleanedOn("refuse")).as("refused device: never contacted").isZero();

        // Without a policy (context badly assembled): no device is reached.
        scheduler.setDeviceApiserverPolicy(null);
        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run(null, "permis"))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("permis")).isEqualTo(1);
    }
}

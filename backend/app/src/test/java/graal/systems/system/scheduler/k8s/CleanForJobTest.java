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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import tools.jackson.databind.ObjectMapper;

/**
 * DELETE /jobs (et /projects) : le ménage des infrastructures et celui des devices tournaient sous
 * {@code Mono.zip} de deux {@code Mono<Void>} — zip annule les autres sources dès que l'une se
 * termine vide. La liste des devices, vide, finissait d'abord : le Job d'un run en cours n'était
 * jamais supprimé (mesuré sur dev le 2026-10-02 : Job allé au bout après un DELETE 202).
 *
 * <p>2026-11-24 : le ménage ne vise plus que les infrastructures et devices où les runs du job ont tourné, en
 * parallèle, chacune bornée — une infrastructure injoignable tenait {@code DELETE /jobs/{id}} ~15 min sur la pile
 * locale (fabric8 épuise ses essais pour chacun des six types, en série).</p>
 */
class CleanForJobTest {

    /** Le banc : des cibles (id → namespace {@code ns-<id>}), un ménage par namespace, compté, ou qui ne répond jamais. */
    private final Map<String, AtomicInteger> cleaned = new ConcurrentHashMap<>();
    private final Set<String> hanging = ConcurrentHashMap.newKeySet();
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    private final List<Infrastructure> infrastructureList = new ArrayList<>();
    private final List<Device> deviceList = new ArrayList<>();
    private final JobManagerInputPort jobs = Mockito.mock(JobManagerInputPort.class);
    /**
     * Vrai : les ports ne rendent les cibles qu'à l'identité SYSTÈME du locataire, comme une liste filtrée par les droits
     * d'un appelant qui ne les lit pas ; l'identité vue par chaque lecture est notée dans {@link #readers}.
     */
    private boolean readableBySystemOnly;
    private final List<String> readers = new java.util.concurrent.CopyOnWriteArrayList<>();
    private KubernetesUtils utils;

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
        KubernetesUtils utils = Mockito.mock(KubernetesUtils.class);
        this.utils = utils;
        org.mockito.stubbing.Answer<Mono<Void>> menage = i -> {
            String namespace = i.getArgument(1);
            if (this.failing.contains(namespace)) {
                return Mono.error(new IllegalStateException("ménage incomplet dans " + namespace + " (jobs, pods)"));
            }
            return this.hanging.contains(namespace) ? Mono.never() : Mono.fromRunnable(() -> this.cleaned.get(namespace).incrementAndGet());
        };
        // Le ménage d'un JOB passe par la variante qui échoue quand un type reste ; celui d'un projet, par l'autre.
        when(utils.deleteResourcesWithLabelsOrFail(any(), anyString(), any())).thenAnswer(menage);
        when(utils.deleteAllResourcesWithLabels(any(), anyString(), any())).thenAnswer(menage);
        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        when(namespaces.getRunNamespace(any(), any())).thenAnswer(i -> ((KubernetesTarget) i.getArgument(1)).getNamespace());
        KubernetesClientFactory factory = new KubernetesClientFactory() {
            @Override
            public <T> Mono<T> usingKubeClientWhen(KubernetesTarget t, Function<KubernetesClient, Mono<T>> toExecute) {
                return Mono.defer(() -> toExecute.apply(Mockito.mock(KubernetesClient.class)));
            }

            @Override
            public <T> Mono<T> usingKubeClient(KubernetesTarget t, Function<KubernetesClient, T> toExecute) {
                return Mono.fromCallable(() -> toExecute.apply(Mockito.mock(KubernetesClient.class)));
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
        // La politique d'adresse des devices (ADR 0027) : tout permis ici (violation vide), sauf test dédié.
        scheduler.setDeviceApiserverPolicy(Mockito.mock(graal.systems.system.domain.DeviceApiserverPolicy.class));
        // Revue K2/K4 (mineur 2) : l'apiserver à l'heure du ménage (les tests du décalage règlent la leur).
        scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());
        return scheduler;
    }

    /** Les cibles telles que les rend le port à l'identité du contexte Reactor (voir {@link #readableBySystemOnly}). */
    private <T> Flux<T> readable(String kind, graal.systems.core.Tenant tenant, List<T> targets) {
        return org.springframework.security.core.context.ReactiveSecurityContextHolder.getContext()
                .map(c -> c.getAuthentication())
                .map(a -> graal.systems.core.SystemAuthentications.isSystem(a)
                        && a instanceof graal.systems.core.InternalAuthentication internal && tenant.getId().equals(internal.getTenantId())
                        ? "système de " + internal.getTenantId() : String.valueOf(a.getPrincipal()))
                .defaultIfEmpty("anonyme")
                .doOnNext(who -> this.readers.add(kind + " : " + who))
                .flatMapMany(who -> !this.readableBySystemOnly || who.startsWith("système de ") ? Flux.fromIterable(targets) : Flux.empty());
    }

    private static Job job() {
        return TemplateModels.job(TemplateModels.options("bash"));
    }

    @Test
    @DisplayName("DELETE d'un job : le ménage de l'infrastructure a lieu même quand la liste des devices finit d'abord, vide")
    void infrastructureCleanupIsNotCancelledByAnEmptyDeviceList() {
        infrastructure("infra");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ofMillis(100));

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run("infra", null))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("infra")).as("ménage du job sur l'infrastructure").isEqualTo(1);

        scheduler.cleanForProject(TemplateModels.tenant(), new graal.systems.system.Project(), List.of(run("infra", null))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("infra")).as("ménage du projet sur l'infrastructure").isEqualTo(2);
    }

    @Test
    @DisplayName("DELETE d'un job : seules les infrastructures et devices où ses runs ont tourné sont visités")
    void onlyTheTargetsOfItsRunsAreVisited() {
        infrastructure("a");
        infrastructure("b");
        infrastructure("globale-morte");
        device("d1");
        device("d2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run("a", null), run("a", null), run(null, "d2")))
                .block(Duration.ofSeconds(10));

        assertThat(cleanedOn("a")).as("deux runs sur a : un seul ménage").isEqualTo(1);
        assertThat(cleanedOn("b")).as("aucun run du job sur b").isZero();
        assertThat(cleanedOn("globale-morte")).as("aucun run du job sur l'infrastructure globale").isZero();
        assertThat(cleanedOn("d2")).isEqualTo(1);
        assertThat(cleanedOn("d1")).isZero();
    }

    @Test
    @DisplayName("DELETE d'un job : infrastructures et devices lus sous l'identité système du locataire — une cible que l'appelant ne lit pas est nettoyée")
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

        assertThat(this.readers).as("identité de chaque lecture des cibles")
                .containsExactlyInAnyOrder("infrastructures : système de energie-demo", "devices : système de energie-demo");
        assertThat(cleanedOn("a")).as("infrastructure du run, illisible par l'appelant").isEqualTo(1);
        assertThat(cleanedOn("d2")).as("device du run, illisible par l'appelant").isEqualTo(1);
        assertThat(cleanedOn("d1")).as("aucun run du job sur d1").isZero();
        // La suppression reste bornée au locataire, au projet et au job.
        Mockito.verify(this.utils, Mockito.times(2)).deleteResourcesWithLabelsOrFail(any(), anyString(), Mockito.eq(Map.of(
                KubernetesUtils.TENANT_ID, TemplateModels.tenant().getId(),
                KubernetesUtils.PROJECT_ID, job().getProjectId(),
                KubernetesUtils.JOB_ID, job().getId())));
    }

    @Test
    @DisplayName("DELETE d'un job sans run : rien à supprimer dans Kubernetes, aucune cible visitée")
    void aJobWithoutRunsTouchesNoTarget() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of()).block(Duration.ofSeconds(10));

        assertThat(cleanedOn("a")).isZero();
        assertThat(cleanedOn("d1")).isZero();
    }

    @Test
    @DisplayName("un run sans infrastructure ni device (ancien, jamais placé) : toutes les cibles sont balayées, comme avant")
    void aRunWithoutTargetKeepsTheSweepOfEveryTarget() {
        infrastructure("a");
        infrastructure("b");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);

        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run(null, null))).block(Duration.ofSeconds(10));

        assertThat(List.of(cleanedOn("a"), cleanedOn("b"), cleanedOn("d1"))).containsExactly(1, 1, 1);
    }

    @Test
    @DisplayName("une infrastructure injoignable n'empêche pas la suppression : une borne par cible, en parallèle, les autres nettoyées")
    void anUnreachableInfrastructureIsBoundedAndDoesNotBlockTheOthers() {
        infrastructure("a");
        infrastructure("injoignable");
        infrastructure("injoignable-2");
        this.hanging.add("ns-injoignable");
        this.hanging.add("ns-injoignable-2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.jobCleanupTimeout = Duration.ofSeconds(1);

        long t0 = System.nanoTime();
        scheduler.cleanForJob(TemplateModels.tenant(), job(),
                        List.of(run("a", null), run("injoignable", null), run("injoignable-2", null)))
                .block(Duration.ofSeconds(10));
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(cleanedOn("a")).isEqualTo(1);
        // En PARALLÈLE : deux cibles muettes coûtent une borne, pas deux ; et l'erreur ne remonte pas (le job part).
        assertThat(ms).as("durée du ménage (ms)").isBetween(950L, 1_900L);
        assertThat(KubernetesJobSchedulerAdapter.JOB_CLEANUP_TIMEOUT).isEqualTo(Duration.ofSeconds(30));
    }

    @Test
    @DisplayName("ménage abandonné à son délai : le fil bloqué dans fabric8 est interrompu, les types suivants ne sont pas tentés")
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
                // ce que fait fabric8 : l'interruption remise, une KubernetesClientException levée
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

        assertThat(interrupted).as("le fil bloqué a été interrompu").hasValue(1);
        Mockito.verify(client, Mockito.never()).apps();
        Mockito.verify(client, Mockito.never()).services();
        Mockito.verify(client, Mockito.never()).pods();
    }

    @Test
    @DisplayName("clean-tenant : supprime les objets d'un job disparu ; une cible muette est bornée et sautée")
    void cleanTenantRemovesTheObjectsOfADeletedJobAndSkipsAMuteTarget() {
        infrastructure("a");
        infrastructure("muette");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.targetCleanupTimeout = Duration.ofMillis(500);
        when(this.utils.findResourcesWithLabels(any(), anyString(), Mockito.eq("energie-demo"))).thenAnswer(i -> "ns-muette".equals(i.getArgument(1))
                ? Flux.never() : Flux.just(new KubernetesUtils.RunObject("ns-a", "job-supprime", "run-1", java.time.Instant.now().minus(Duration.ofHours(2)))));
        when(this.jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.empty());
        when(this.utils.deleteResourcesWithLabels(any(), anyString(), any())).thenAnswer(i -> Mono.fromRunnable(
                () -> this.cleaned.get((String) i.getArgument(1)).incrementAndGet()));

        long t0 = System.nanoTime();
        scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(10));
        long ms = (System.nanoTime() - t0) / 1_000_000;

        assertThat(cleanedOn("a")).as("objets du job disparu supprimés").isEqualTo(1);
        assertThat(cleanedOn("muette")).isZero();
        assertThat(ms).as("durée (ms)").isLessThan(2_000L);
        Mockito.verify(this.utils).deleteResourcesWithLabels(any(), Mockito.eq("ns-a"),
                Mockito.eq(Map.of(KubernetesUtils.TENANT_ID, "energie-demo", KubernetesUtils.JOB_ID, "job-supprime")));
    }

    @Test
    @DisplayName("DELETE d'un job : une infrastructure ou un device de ses runs introuvable pour le locataire est nommé au journal (objets possiblement laissés)")
    void anUnmatchedTargetOfItsRunsIsNamed() {
        infrastructure("a");
        device("d1");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lignes = new ch.qos.logback.core.read.ListAppender<>();
        lignes.start();
        logger.addAppender(lignes);
        try {
            Job job = job();
            scheduler.cleanForJob(TemplateModels.tenant(), job, List.of(run("a", null), run("infra-retiree", null), run(null, "device-retire")))
                    .block(Duration.ofSeconds(10));
            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(cleanedOn("d1")).isZero();
            assertThat(lignes.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Ménage du job " + job.getId(), "infrastructure", "[infra-retiree]", "possiblement laissés"))
                    .anySatisfy(m -> assertThat(m).contains("Ménage du job " + job.getId(), "device", "[device-retire]", "possiblement laissés"))
                    .noneSatisfy(m -> assertThat(m).contains("[a]"));
        } finally {
            logger.detachAppender(lignes);
        }
    }

    /** Un objet du namespace partagé du banc (un apiserver simulé en CRUD), avec ses labels. */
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
     * Revue sécurité du 2026-11-25 (BLOQUANT) : sur une infrastructure globale, le namespace des runs est PARTAGÉ.
     * {@code clean-tenant} listait tout objet portant {@code job_id}/{@code run_id}, sans filtre de locataire, et
     * supprimait par le SEUL {@code job_id} chaque job inconnu du locataire X : les runs en cours de Y étaient tués.
     * Ici contre un apiserver simulé (CRUD), avec le VRAI {@link KubernetesUtils} : les objets de Y — même celui qui
     * porte le {@code job_id} d'un job disparu de X —, et un objet sans {@code tenant_id}, restent intacts.
     */
    @Test
    @DisplayName("clean-tenant sur un namespace partagé : les objets d'un AUTRE locataire restent ; ceux du locataire sans job en base partent")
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
                // X : un job supprimé de la base (ses objets partent), un job connu avec un run connu et un run disparu.
                object(client, kind, "x-job-disparu", Map.of(t, x, p, "p-x", j, "job-disparu", r, "r-x1"));
                object(client, kind, "x-run-vivant", Map.of(t, x, p, "p-x", j, "job-x", r, "run-x-vivant"));
                object(client, kind, "x-run-disparu", Map.of(t, x, p, "p-x", j, "job-x", r, "run-x-disparu"));
                // Y : un run EN COURS, inconnu de X, et un objet qui porte le job_id du job disparu de X (collision).
                object(client, kind, "y-en-cours", Map.of(t, "locataire-y", p, "p-y", j, "job-y", r, "r-y1"));
                object(client, kind, "y-collision", Map.of(t, "locataire-y", p, "p-y", j, "job-disparu", r, "r-y2"));
                // Sans tenant_id (d'avant les labels de locataire) : jamais listé, jamais supprimé.
                object(client, kind, "sans-locataire", Map.of(j, "job-anonyme", r, "r-z"));
            }

            Infrastructure global = new Infrastructure();
            global.setId("globale");
            global.setName("infrastructure globale");
            KubernetesTarget target = target("globale");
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
            alive.setId("run-x-vivant");
            // Le dépôt est borné au locataire X : il ne connaît que job-x.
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
            // L'apiserver date les objets de leur création : deux heures plus tard, ils ont passé l'âge minimal du ménage.
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());

            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));

            assertThat(names(client)).as("objets restants du namespace partagé").containsExactlyInAnyOrder(
                    "configmap/x-run-vivant", "job/x-run-vivant", "pod/x-run-vivant",
                    "configmap/y-en-cours", "job/y-en-cours", "pod/y-en-cours",
                    "configmap/y-collision", "job/y-collision", "pod/y-collision",
                    "configmap/sans-locataire", "job/sans-locataire", "pod/sans-locataire");
            // Le dépôt n'est interrogé que pour les jobs de X, jamais pour ceux d'un autre locataire.
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), Mockito.eq("job-y"));
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), Mockito.eq("job-anonyme"));
        } finally {
            server.destroy();
        }
    }

    @Test
    @DisplayName("un type non supprimé (apiserver qui répond en erreur) : le job part, les objets laissés sont nommés au journal")
    void aFailedKindIsNamedAndDoesNotBlockTheDeletion() {
        infrastructure("a");
        infrastructure("en-erreur");
        this.failing.add("ns-en-erreur");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lignes = new ch.qos.logback.core.read.ListAppender<>();
        lignes.start();
        logger.addAppender(lignes);
        try {
            Job job = job();
            scheduler.cleanForJob(TemplateModels.tenant(), job, List.of(run("a", null), run("en-erreur", null)))
                    .block(Duration.ofSeconds(10));
            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(lignes.list).map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Job " + job.getId(), "objets Kubernetes LAISSÉS", "en-erreur",
                            "namespace ns-en-erreur", "job_id=" + job.getId(), "ménage incomplet", "clean-tenant"));
        } finally {
            logger.detachAppender(lignes);
        }
    }

    private static graal.systems.system.Project project() {
        graal.systems.system.Project project = new graal.systems.system.Project();
        project.setId("p-supprime");
        project.setName("projet supprimé");
        return project;
    }

    /**
     * 2026-11-25 : {@code DELETE /projects/{id}} visitait TOUTES les cibles du locataire, sans borne — plus de 900 s sur la
     * pile locale (infrastructures au jeton expiré). Comme un job depuis #926 : les cibles des runs du projet, en
     * parallèle, chacune bornée ; une cible muette est nommée au journal et le projet part quand même.
     */
    @Test
    @DisplayName("DELETE d'un projet : cibles de ses runs seulement, en parallèle, une cible muette bornée et nommée au journal ; labels tenant_id + project_id")
    void aProjectCleanupIsBoundedAndOnlyVisitsTheTargetsOfItsRuns() {
        infrastructure("a");
        infrastructure("muette");
        infrastructure("muette-2");
        infrastructure("sans-run");
        device("d1");
        this.hanging.add("ns-muette");
        this.hanging.add("ns-muette-2");
        KubernetesJobSchedulerAdapter scheduler = scheduler(Duration.ZERO);
        scheduler.jobCleanupTimeout = Duration.ofSeconds(1);
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(KubernetesJobSchedulerAdapter.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lignes = new ch.qos.logback.core.read.ListAppender<>();
        lignes.start();
        logger.addAppender(lignes);
        try {
            long t0 = System.nanoTime();
            scheduler.cleanForProject(TemplateModels.tenant(), project(),
                    List.of(run("a", null), run("muette", null), run("muette-2", null), run("a", null))).block(Duration.ofSeconds(10));
            long ms = (System.nanoTime() - t0) / 1_000_000;

            assertThat(cleanedOn("a")).isEqualTo(1);
            assertThat(cleanedOn("sans-run")).as("aucun run du projet sur cette infrastructure").isZero();
            assertThat(cleanedOn("d1")).as("aucun run du projet sur ce device").isZero();
            assertThat(ms).as("deux cibles muettes coûtent UNE borne (ms)").isBetween(950L, 1_900L);
            Mockito.verify(this.utils, Mockito.times(3)).deleteResourcesWithLabelsOrFail(any(), anyString(), Mockito.eq(Map.of(
                    KubernetesUtils.TENANT_ID, TemplateModels.tenant().getId(), KubernetesUtils.PROJECT_ID, "p-supprime")));
            Mockito.verify(this.utils, Mockito.never()).deleteAllResourcesWithLabels(any(), anyString(), any());
            assertThat(lignes.list).filteredOn(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .anySatisfy(m -> assertThat(m).contains("Projet p-supprime", "objets Kubernetes LAISSÉS", "muette", "namespace ns-muette",
                            "tenant_id=energie-demo, project_id=p-supprime", "pas de réponse en 1 s", "clean-tenant"))
                    .anySatisfy(m -> assertThat(m).contains("Projet p-supprime", "muette-2"));
        } finally {
            logger.detachAppender(lignes);
        }
    }

    @Test
    @DisplayName("DELETE d'un projet sans run : aucune cible visitée ; un run jamais placé : toutes les cibles, bornées")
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
     * Le ménage d'un projet sur un namespace PARTAGÉ (infrastructure globale), contre un apiserver simulé (CRUD) et le VRAI
     * {@link KubernetesUtils} : seuls les objets du locataire ET du projet partent ; ceux d'un autre locataire au même
     * {@code project_id}, d'un autre projet du locataire et sans {@code tenant_id} restent.
     */
    @Test
    @DisplayName("DELETE d'un projet sur un namespace partagé : les objets d'un AUTRE locataire (même project_id) et d'un autre projet restent")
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
                object(client, kind, "x-projet-supprime", Map.of(t, x, p, "p-supprime", j, "job-1", r, "r-1"));
                object(client, kind, "x-autre-projet", Map.of(t, x, p, "p-autre", j, "job-2", r, "r-2"));
                object(client, kind, "y-meme-project-id", Map.of(t, "locataire-y", p, "p-supprime", j, "job-y", r, "r-y"));
                object(client, kind, "sans-locataire", Map.of(p, "p-supprime", j, "job-z", r, "r-z"));
            }
            Infrastructure global = new Infrastructure();
            global.setId("globale");
            global.setName("infrastructure globale");
            KubernetesTarget target = target("globale");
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

            scheduler.cleanForProject(TemplateModels.tenant(), project(), List.of(run("globale", null))).block(Duration.ofSeconds(30));

            assertThat(names(client)).as("objets restants du namespace partagé").containsExactlyInAnyOrder(
                    "configmap/x-autre-projet", "job/x-autre-projet", "pod/x-autre-projet",
                    "configmap/y-meme-project-id", "job/y-meme-project-id", "pod/y-meme-project-id",
                    "configmap/sans-locataire", "job/sans-locataire", "pod/sans-locataire");
        } finally {
            server.destroy();
        }
    }

    /** L'adaptateur contre l'apiserver simulé {@code client} : une infrastructure globale (namespace partagé), sans device. */
    private KubernetesJobSchedulerAdapter crudScheduler(KubernetesClient client) {
        Infrastructure global = new Infrastructure();
        global.setId("globale");
        global.setName("infrastructure globale");
        KubernetesTarget target = target("globale");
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
        // Revue K2/K4 (mineur 2) : l'heure de l'apiserver simulé suit l'horloge du ménage, sauf test du décalage.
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
     * Revue sécurité de K4 (2026-11-25, MAJEUR) : la ligne d'un run est écrite dans la MÊME transaction que la création de
     * ses objets, et n'est visible qu'au commit. Un passage du ménage dans cette fenêtre voyait le run « inconnu » et
     * supprimait le Job, les ConfigMaps et les pods d'un run qui démarre. Les objets plus jeunes que
     * {@code graal.system.orphan-sweep.min-age} (PT1H, plancher 15 min) sont désormais ignorés — par {@code clean-tenant}
     * comme par le balayage périodique. L'apiserver simulé date chaque objet de sa création, comme un vrai : l'âge se
     * règle par l'horloge du ménage.
     */
    @Test
    @DisplayName("ménage : un objet RÉCENT dont le run (ou le job) n'est pas encore validé reste ; ancien et toujours inconnu, il part ; plancher de 15 min")
    void recentObjectsOfARunNotYetCommittedAreNeverDeleted() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            String t = KubernetesUtils.TENANT_ID;
            String p = KubernetesUtils.PROJECT_ID;
            String j = KubernetesUtils.JOB_ID;
            String r = KubernetesUtils.RUN_ID;
            for (String kind : List.of("configmap", "job", "pod")) {
                // Le run qui démarre : objets créés à l'instant, ligne pas encore validée (job connu, run inconnu).
                object(client, kind, "run-qui-demarre", Map.of(t, x, p, "p-x", j, "job-x", r, "run-neuf"));
                // Un job créé dans la même transaction que son premier run : inconnu en base lui aussi.
                object(client, kind, "job-qui-demarre", Map.of(t, x, p, "p-x", j, "job-neuf", r, "run-du-job-neuf"));
            }
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            when(this.jobs.findJobByJobId(any(), anyString())).thenReturn(Mono.empty());
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.empty());
            KubernetesJobSchedulerAdapter scheduler = crudScheduler(client);
            List<String> all = List.of("configmap/run-qui-demarre", "job/run-qui-demarre", "pod/run-qui-demarre",
                    "configmap/job-qui-demarre", "job/job-qui-demarre", "pod/job-qui-demarre");

            // À l'instant (défaut PT1H) : rien ne part, le dépôt n'est même pas interrogé.
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("objets de moins d'une heure").containsExactlyInAnyOrderElementsOf(all);
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), anyString());

            // Réglage trop bas (PT1S) : relevé au plancher de 15 min ; des objets de 5 min restent.
            scheduler.orphanMinAge = Duration.ofSeconds(1);
            assertThat(scheduler.effectiveOrphanMinAge()).isEqualTo(Duration.ofMinutes(15));
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofMinutes(5));
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("objets de 5 min, plancher de 15 min").containsExactlyInAnyOrderElementsOf(all);

            // Deux heures plus tard, run et job toujours inconnus : de vrais orphelins, ils partent.
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("orphelins de deux heures").isEmpty();
        } finally {
            server.destroy();
        }
    }

    /**
     * Le second garde du balayage PÉRIODIQUE (revue sécurité de K4) : un candidat n'est supprimé que si la mémoire du
     * leader l'a déjà vu inconnu au passage précédent. {@code confirmed} faux : rien ne part, la clé est soumise.
     */
    @Test
    @DisplayName("ménage : un orphelin ancien que la mémoire du leader ne confirme pas reste ; confirmé au passage suivant, il part")
    void anUnconfirmedCandidateStays() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            for (String kind : List.of("configmap", "job", "pod")) {
                object(client, kind, "run-orphelin", Map.of(KubernetesUtils.TENANT_ID, x, KubernetesUtils.PROJECT_ID, "p-x",
                        KubernetesUtils.JOB_ID, "job-x", KubernetesUtils.RUN_ID, "run-orphelin"));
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
            assertThat(submitted).containsExactly(x + "/" + SHARED + "/job-x/run-orphelin");

            scheduler.cleanTarget(TemplateModels.tenant(), submitted::contains).block(Duration.ofSeconds(30));
            assertThat(names(client)).isEmpty();
        } finally {
            server.destroy();
        }
    }

    /**
     * Revue sécurité de K2/K4 (2026-11-25, mineur 2) : l'âge d'un objet se mesure aussi à l'horloge de l'APISERVER qui a
     * posé sa {@code creationTimestamp}. Un apiserver de device en retard de deux heures sur graal-api faisait passer
     * les objets d'un run qui démarre pour des orphelins de deux heures.
     */
    @Test
    @DisplayName("ménage : apiserver en retard de 2 h sur graal-api → les objets d'un run qui démarre restent ; heure de l'apiserver illisible → cible sautée")
    void anApiserverBehindGraalApiNeverMakesARunningRunAnOrphan() {
        io.fabric8.kubernetes.client.server.mock.KubernetesMockServer server = crudServer();
        try (KubernetesClient client = server.createClient()) {
            String x = TemplateModels.tenant().getId();
            for (String kind : List.of("configmap", "job", "pod")) {
                object(client, kind, "run-qui-demarre", Map.of(KubernetesUtils.TENANT_ID, x, KubernetesUtils.PROJECT_ID, "p-x",
                        KubernetesUtils.JOB_ID, "job-x", KubernetesUtils.RUN_ID, "run-neuf"));
            }
            Job known = new Job();
            known.setId("job-x");
            known.setProjectId("p-x");
            when(this.jobs.findJobByJobId(any(), Mockito.eq("job-x"))).thenReturn(Mono.just(known));
            when(this.jobs.findRunsByJobId(any(), Mockito.eq("job-x"))).thenReturn(Flux.empty());
            KubernetesJobSchedulerAdapter scheduler = crudScheduler(client);
            // graal-api a deux heures d'avance sur l'apiserver (l'apiserver simulé date les objets à l'heure réelle).
            scheduler.orphanClock = java.time.Clock.offset(java.time.Clock.systemUTC(), Duration.ofHours(2));
            scheduler.apiserverClock = c -> Optional.of(java.time.Instant.now());

            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).as("objets d'un run en création, apiserver en retard").hasSize(3);
            Mockito.verify(this.jobs, Mockito.never()).findJobByJobId(any(), anyString());

            // Heure de l'apiserver illisible : la cible est sautée, rien ne part, même vieux pour graal-api.
            scheduler.apiserverClock = c -> Optional.empty();
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).hasSize(3);

            // Les deux horloges d'accord, deux heures plus tard : vrais orphelins, ils partent.
            scheduler.apiserverClock = c -> Optional.of(scheduler.orphanClock.instant());
            scheduler.cleanTarget(TemplateModels.tenant()).block(Duration.ofSeconds(30));
            assertThat(names(client)).isEmpty();
        } finally {
            server.destroy();
        }
        // L'instant retenu : le plus ancien des deux ; sans heure de l'apiserver, refus.
        java.time.Instant t = java.time.Instant.parse("2026-11-25T12:00:00Z");
        assertThat(KubernetesJobSchedulerAdapter.orphanNow(t, Optional.of(t.minus(Duration.ofHours(2))), Duration.ofHours(1), "t"))
                .isEqualTo(t.minus(Duration.ofHours(2)));
        assertThat(KubernetesJobSchedulerAdapter.orphanNow(t, Optional.of(t.plus(Duration.ofHours(2))), Duration.ofHours(1), "t")).isEqualTo(t);
        assertThatThrownBy(() -> KubernetesJobSchedulerAdapter.orphanNow(t, Optional.empty(), Duration.ofHours(1), "t"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("heure de l'apiserver : l'en-tête Date de GET /version (même sur un refus) ; apiserver injoignable → vide")
    void apiserverTimeIsTheDateHeaderOfItsVersionResponse() throws Exception {
        com.sun.net.httpserver.HttpServer http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        java.util.concurrent.atomic.AtomicReference<String> path = new java.util.concurrent.atomic.AtomicReference<>();
        // Le serveur HTTP du JDK pose lui-même l'en-tête Date (son heure) sur toute réponse, un refus compris.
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
    @DisplayName("ménage : un objet d'âge inconnu (creationTimestamp absent ou illisible) est tenu pour récent")
    void anObjectOfUnknownAgeIsTreatedAsRecent() {
        io.fabric8.kubernetes.api.model.ConfigMap sans = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("a").endMetadata().build();
        io.fabric8.kubernetes.api.model.ConfigMap illisible = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("b").withCreationTimestamp("hier").endMetadata().build();
        io.fabric8.kubernetes.api.model.ConfigMap date = new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName("c").withCreationTimestamp("2026-11-25T08:00:00Z").endMetadata().build();
        java.time.Instant now = java.time.Instant.parse("2026-11-25T12:00:00Z");
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", null).youngerThan(Duration.ofHours(1), now)).isTrue();
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", java.time.Instant.parse("2026-11-25T11:30:00Z")).youngerThan(Duration.ofHours(1), now)).isTrue();
        assertThat(new KubernetesUtils.RunObject("ns", "j", "r", java.time.Instant.parse("2026-11-25T10:30:00Z")).youngerThan(Duration.ofHours(1), now)).isFalse();
        assertThat(KubernetesUtils.creationTimestamp(sans)).isNull();
        assertThat(KubernetesUtils.creationTimestamp(illisible)).isNull();
        assertThat(KubernetesUtils.creationTimestamp(date)).isEqualTo(java.time.Instant.parse("2026-11-25T08:00:00Z"));
    }

    @Test
    @DisplayName("ménage : un device dont l'apiserver n'est plus permis (politique ADR 0027 rejouée) n'est pas joint — clean-tenant et DELETE d'un job")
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
        assertThat(cleanedOn("refuse")).as("device refusé : jamais joint").isZero();

        // Sans politique (contexte mal monté) : aucun device n'est joint.
        scheduler.setDeviceApiserverPolicy(null);
        scheduler.cleanForJob(TemplateModels.tenant(), job(), List.of(run(null, "permis"))).block(Duration.ofSeconds(10));
        assertThat(cleanedOn("permis")).isEqualTo(1);
    }
}

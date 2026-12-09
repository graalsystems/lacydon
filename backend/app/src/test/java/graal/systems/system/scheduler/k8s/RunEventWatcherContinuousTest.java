package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.Utils;
import graal.systems.jdbc.cluster.LeaderElection;
import graal.systems.jdbc.cluster.ReplicaBus;
import graal.systems.k8s.KubernetesClientFactory;
import graal.systems.k8s.KubernetesUtils;
import graal.systems.k8s.NamespaceUtils;
import graal.systems.system.adapter.InfrastructureRepositoryAdapter;
import graal.systems.system.adapter.TenantRegistryAdapter;
import graal.systems.system.port.EventManagerInputPort;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.ObjectReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * Revue sécurité (2026-10-19, point 12) : la garde « un run FINI ne se réécrit pas » ne doit pas casser un
 * job CONTINU (Deployment). Ce que le {@link RunEventWatcher} traduit pour le pod d'un Deployment qui
 * redémarre (crash, reprogrammation) : {@code started}/{@code running} à chaque démarrage du conteneur
 * principal, et RIEN pour ses échecs ({@code BackOff}, {@code Failed}, {@code Killing}) — seul un JOB
 * émet {@code failed}. Donc jamais {@code failed} puis {@code running} : la séquence que la garde
 * refuserait n'existe pas pour un Deployment.
 */
class RunEventWatcherContinuousTest {

    static final String NS = "graal-run";
    static final String JOB = "job-continu";
    static final String RUN = "run-continu";

    @Test
    @DisplayName("Deployment qui redémarre : started/running à chaque démarrage, aucun failed (BackOff, Failed, Killing ignorés)")
    void aRestartingDeploymentNeverEmitsFailedThenRunning() {
        KubernetesClient client = Mockito.mock(KubernetesClient.class);
        Pod pod = new PodBuilder().withNewMetadata().withName("pod-1").withLabels(Map.of(
                        KubernetesUtils.TENANT_ID, "tenant-a", KubernetesUtils.PROJECT_ID, "projet-1",
                        KubernetesUtils.JOB_ID, JOB, KubernetesUtils.RUN_ID, RUN, KubernetesUtils.POD_TYPE, "main"))
                .endMetadata().build();
        @SuppressWarnings("unchecked")
        io.fabric8.kubernetes.client.dsl.MixedOperation<Pod, io.fabric8.kubernetes.api.model.PodList, io.fabric8.kubernetes.client.dsl.PodResource> pods =
                Mockito.mock(io.fabric8.kubernetes.client.dsl.MixedOperation.class);
        @SuppressWarnings("unchecked")
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<Pod, io.fabric8.kubernetes.api.model.PodList, io.fabric8.kubernetes.client.dsl.PodResource> inNs =
                Mockito.mock(io.fabric8.kubernetes.client.dsl.NonNamespaceOperation.class);
        io.fabric8.kubernetes.client.dsl.PodResource resource = Mockito.mock(io.fabric8.kubernetes.client.dsl.PodResource.class);
        Mockito.when(client.pods()).thenReturn(pods);
        Mockito.when(pods.inNamespace(NS)).thenReturn(inNs);
        Mockito.when(inNs.withName("pod-1")).thenReturn(resource);
        Mockito.when(resource.get()).thenReturn(pod);

        NamespaceUtils namespaces = Mockito.mock(NamespaceUtils.class);
        Mockito.when(namespaces.isRunNamespace(NS)).thenReturn(true);
        TenantRegistryAdapter tenants = Mockito.mock(TenantRegistryAdapter.class);
        Tenant tenant = new Tenant();
        tenant.setId("tenant-a");
        Mockito.when(tenants.findTenantById(anyString())).thenReturn(Mono.just(tenant));
        EventManagerInputPort events = Mockito.mock(EventManagerInputPort.class);
        Mockito.when(events.createEventForObjectTypeAndId(any(), any())).thenAnswer(call -> Mono.just(call.getArgument(1)));
        RunEventWatcher watcher = new RunEventWatcher(Mockito.mock(KubernetesClientFactory.class), namespaces, tenants,
                Mockito.mock(InfrastructureRepositoryAdapter.class), events, Mockito.mock(LeaderElection.class), Mockito.mock(ReplicaBus.class),
                true, 60, "", true);

        String started = "Started container " + Utils.sig40(JOB, RUN) + "-driver";
        watcher.onEvent(client, podEvent("Started", started, "2026-10-19T10:00:00Z"));
        watcher.onEvent(client, podEvent("BackOff", "Back-off restarting failed container", "2026-10-19T10:01:00Z"));
        watcher.onEvent(client, podEvent("Failed", "Error: container exited", "2026-10-19T10:01:05Z"));
        watcher.onEvent(client, podEvent("Killing", "Stopping container", "2026-10-19T10:01:06Z"));
        watcher.onEvent(client, podEvent("Started", started, "2026-10-19T10:02:00Z"));

        ArgumentCaptor<graal.systems.system.Event> emitted = ArgumentCaptor.forClass(graal.systems.system.Event.class);
        Mockito.verify(events, Mockito.times(2)).createEventForObjectTypeAndId(any(), emitted.capture());
        assertThat(emitted.getAllValues()).extracting(graal.systems.system.Event::getType).containsExactly("started", "started");
        assertThat(emitted.getAllValues()).extracting(e -> e.getMetadata().any().get("status")).containsOnly("running");
    }

    private static Event podEvent(String reason, String message, String at) {
        Event event = new Event();
        ObjectReference involved = new ObjectReference();
        involved.setKind("Pod");
        involved.setName("pod-1");
        involved.setNamespace(NS);
        event.setInvolvedObject(involved);
        event.setReason(reason);
        event.setMessage(message);
        event.setFirstTimestamp(at);
        return event;
    }
}

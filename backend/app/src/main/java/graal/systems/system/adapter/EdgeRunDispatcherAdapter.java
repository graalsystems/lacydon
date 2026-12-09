package graal.systems.system.adapter;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Device;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import reactor.core.publisher.Mono;

import java.util.Optional;

/**
 * Le chemin d'exécution d'un device en mode {@code agent} (ADR 0085) : un run n'y passe PAS par
 * l'ordonnanceur Kubernetes. Il devient une commande signée, rangée dans la boîte d'envoi
 * ({@code s_system.device_message}) puis publiée sur le broker ; le statut revient par les
 * événements du device.
 */
public interface EdgeRunDispatcherAdapter {

    /**
     * Le refus nommé (400) d'un run qui ne peut pas partir vers ce device : mode agent coupé
     * ({@code EDGE_DISABLED}), type de job hors des quatre ({@code DEVICE_JOB_TYPE_UNSUPPORTED}),
     * identité, secret ou identifiants de registre ({@code DEVICE_IDENTITY_UNSUPPORTED}). Vide sinon.
     */
    Optional<RuntimeException> refusal(Device device, Job job);

    /**
     * Construit la commande (spec, fichiers, échéance) et la range dans la boîte d'envoi, RETENUE ;
     * rend le run au statut {@code pending}. Un refus (spec trop grosse, image interdite) sort ici,
     * avant que le run ne soit écrit avec son statut.
     */
    Mono<JobRun> dispatch(Tenant tenant, Device device, Job job, JobRun run);

    /**
     * Le run est écrit avec son statut : sa commande peut partir (sans cet appel, elle part quand même
     * à l'échéance de sa retenue). Écrire le statut APRÈS l'événement du device l'écraserait.
     */
    Mono<Void> release(Tenant tenant, Device device, JobRun run);

    /** {@code kill} d'un run de device agent : une commande {@code cancel}, ou l'état désiré sans ce service. */
    Mono<Void> cancel(Tenant tenant, Device device, Job job, JobRun run);
}

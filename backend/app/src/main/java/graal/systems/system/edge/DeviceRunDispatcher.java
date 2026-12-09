package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.core.date.InstantFactory;
import graal.systems.system.Device;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.adapter.EdgeRunDispatcherAdapter;
import graal.systems.system.port.InstanceTypeManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Le chemin d'un run vers un device en mode {@code agent} (ADR 0085) : {@link EdgeRunSpecBuilder}, puis la
 * boîte d'envoi {@code s_system.device_message} ; l'éditeur ({@link EdgePublisher}) signe et publie.
 * <ul>
 *   <li>run ponctuel : une commande {@code run} à échéance ({@code not_after}, {@code graal.edge.run.not-after},
 *       24 h par défaut), RETENUE jusqu'à ce que le run soit écrit ({@link #release}) ;</li>
 *   <li>service continu (job docker continu) : l'état désiré du device change ({@code generation} + 1) et
 *       une commande {@code desired} COMPLÈTE part ;</li>
 *   <li>{@code kill} : la commande {@code run} est retirée si elle n'est jamais partie, sinon un
 *       {@code cancel} ; pour un service, l'état désiré sans lui.</li>
 * </ul>
 */
@Slf4j
public class DeviceRunDispatcher implements EdgeRunDispatcherAdapter {

    public static final String PENDING = "pending";

    private final EdgeSettings settings;
    private final EdgeKeys keys;
    private final EdgeStore store;
    private final EdgeRunSpecBuilder specs;
    private final InstanceTypeManagerInputPort instanceTypes;
    private final InstantFactory clock;
    private final Runnable wake;

    public DeviceRunDispatcher(EdgeSettings settings, EdgeKeys keys, EdgeStore store, EdgeRunSpecBuilder specs,
                               InstanceTypeManagerInputPort instanceTypes, InstantFactory clock, Runnable wake) {
        this.settings = settings;
        this.keys = keys;
        this.store = store;
        this.specs = specs;
        this.instanceTypes = instanceTypes;
        this.clock = clock;
        this.wake = wake == null ? () -> {
        } : wake;
    }

    /** Le mode agent est-il utilisable, et sinon pourquoi ? */
    Optional<String> disabled() {
        if (!this.settings.enabled()) {
            return Optional.of("graal.edge.enabled is false (GRAAL_EDGE_ENABLED)");
        }
        return this.keys.refusal();
    }

    @Override
    public Optional<RuntimeException> refusal(Device device, Job job) {
        Optional<String> disabled = disabled();
        if (disabled.isPresent()) {
            return Optional.of(StandardErrorCodes.EDGE_DISABLED.wrapAsException(disabled.get()));
        }
        return EdgeRunSpecBuilder.refusal(device, job);
    }

    @Override
    public Mono<JobRun> dispatch(Tenant tenant, Device device, Job job, JobRun run) {
        Optional<RuntimeException> refused = refusal(device, job);
        if (refused.isPresent()) {
            return Mono.error(refused.get());
        }
        Mono<Map<String, InstanceType>> catalogue = this.instanceTypes == null ? Mono.just(Map.of())
                : this.instanceTypes.findInstanceTypes(tenant).collectMap(InstanceType::getId).defaultIfEmpty(Map.of());
        return catalogue
                .flatMap(types -> this.specs.build(tenant, device, job, run, types))
                .flatMap(spec -> "service".equals(spec.get("mode"))
                        ? enqueueService(tenant, device, job, run, spec)
                        : enqueueRun(tenant, device, job, run, spec))
                .then(Mono.fromSupplier(() -> {
                    run.setStatus(PENDING);
                    return run;
                }));
    }

    private Mono<Void> enqueueRun(Tenant tenant, Device device, Job job, JobRun run, Map<String, Object> spec) {
        Instant now = this.clock.now();
        Instant notAfter = now.plus(this.settings.runNotAfter());
        String id = UUID.randomUUID().toString();
        byte[] payload = EdgeMessages.run(id, tenant.getId(), device.getId(), now, notAfter, run.getId(), job.getId(), job.getProjectId(), spec);
        long size = EdgeMessages.envelopeSize(payload.length);
        if (size > this.settings.maxMessageBytes()) {
            return Mono.error(StandardErrorCodes.DEVICE_SPEC_TOO_LARGE.wrapAsException(device.getId(), size, this.settings.maxMessageBytes()));
        }
        EdgeStore.Outgoing message = new EdgeStore.Outgoing(id, tenant.getId(), device.getId(), EdgeMessages.RUN, run.getId(), job.getId(),
                new String(payload, StandardCharsets.UTF_8), notAfter, 0, now);
        log.info("Run {}/{} vers le device agent {} : commande {} en file (échéance {})", job.getId(), run.getId(), device.getId(), id, notAfter);
        return this.store.enqueue(message, now.plus(this.settings.releaseHold()), now);
    }

    private Mono<Void> enqueueService(Tenant tenant, Device device, Job job, JobRun run, Map<String, Object> spec) {
        Instant now = this.clock.now();
        Map<String, Object> service = new LinkedHashMap<>(spec);
        service.put("run_id", run.getId());
        byte[] serviceJson = EdgeJson.write(service);
        long size = EdgeMessages.envelopeSize(serviceJson.length + 256);
        if (size > this.settings.maxMessageBytes()) {
            return Mono.error(StandardErrorCodes.DEVICE_SPEC_TOO_LARGE.wrapAsException(device.getId(), size, this.settings.maxMessageBytes()));
        }
        String id = UUID.randomUUID().toString();
        return this.store.addService(tenant.getId(), device.getId(), run.getId(), job.getId(), new String(serviceJson, StandardCharsets.UTF_8), id,
                        now.plus(this.settings.releaseHold()), now)
                .switchIfEmpty(Mono.error(() -> StandardErrorCodes.DEVICE_NOT_FOUND.wrapAsException(device.getId())))
                .doOnNext(generation -> log.info("Service {}/{} sur le device agent {} : état désiré génération {}", job.getId(), run.getId(), device.getId(), generation))
                .then();
    }

    @Override
    public Mono<Void> release(Tenant tenant, Device device, JobRun run) {
        return this.store.release(tenant.getId(), run.getId(), this.clock.now())
                .doOnNext(n -> {
                    if (n > 0) {
                        this.wake.run();
                    }
                })
                .then();
    }

    @Override
    public Mono<Void> cancel(Tenant tenant, Device device, Job job, JobRun run) {
        Instant now = this.clock.now();
        return this.store.isService(tenant.getId(), run.getId())
                .flatMap(service -> {
                    if (service) {
                        return this.store.removeService(tenant.getId(), device.getId(), run.getId(), UUID.randomUUID().toString(), now)
                                .doOnNext(g -> log.info("Service {} retiré de l'état désiré du device {} (génération {})", run.getId(), device.getId(), g))
                                .then();
                    }
                    return this.store.withdrawRun(tenant.getId(), run.getId(), now)
                            .flatMap(withdrawn -> {
                                if (withdrawn) {
                                    log.info("Run {} tué avant sa publication : commande retirée, rien n'est envoyé au device {}", run.getId(), device.getId());
                                    return Mono.<Void>empty();
                                }
                                String id = UUID.randomUUID().toString();
                                byte[] payload = EdgeMessages.cancel(id, tenant.getId(), device.getId(), now, run.getId());
                                return this.store.enqueue(new EdgeStore.Outgoing(id, tenant.getId(), device.getId(), EdgeMessages.CANCEL, run.getId(),
                                        job.getId(), new String(payload, StandardCharsets.UTF_8), null, 0, now), now, now);
                            });
                })
                .doOnSuccess(v -> this.wake.run());
    }
}

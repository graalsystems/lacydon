package graal.systems.system.edge;

/*-
 * #%L
 * Graal Platform
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.common.FreemarkerRenderer;
import graal.systems.core.Blob;
import graal.systems.core.Metadata;
import graal.systems.core.Tenant;
import graal.systems.core.reactive.Blocking;
import graal.systems.system.BashOptions;
import graal.systems.system.Device;
import graal.systems.system.DockerOptions;
import graal.systems.system.FileLibrary;
import graal.systems.system.InstanceType;
import graal.systems.system.Job;
import graal.systems.system.JobRun;
import graal.systems.system.Library;
import graal.systems.system.LogicalDate;
import graal.systems.system.NotebookOptions;
import graal.systems.system.NotebookRunModel;
import graal.systems.system.Options;
import graal.systems.system.PythonOptions;
import graal.systems.system.RunAttempt;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.TriggerContext;
import graal.systems.system.adapter.RuntimeImageAdapter;
import graal.systems.system.port.LibraryManagerInputPort;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.core.io.buffer.DataBufferUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Le contrat de run edge ({@code EdgeRunSpec} v1, devices/protocole-v1.md §4.1) construit depuis un
 * job : PAS de manifeste Kubernetes, une spec versionnée que l'agent traduit lui-même dans son gabarit
 * PSA {@code restricted}. Quatre types (ADR 0085 §5) :
 * <ul>
 *   <li>{@code python}, {@code bash}, {@code notebook} : le {@code run.sh} des gabarits EXISTANTS
 *       ({@code python.run.sh.ftl}…), rendu avec {@code workspaceDir = /graal/workspace} (les fichiers
 *       de la spec sont montés en lecture seule sous {@code /graal}) ;</li>
 *   <li>{@code docker} : son image, l'entrée de l'image ou {@code command} par {@code /bin/sh -c}, comme
 *       {@code job.yaml.ftl} ; {@code mode = service} pour un job continu.</li>
 * </ul>
 * <p>Une bibliothèque FICHIER du job part DANS la spec ({@code workspace/<nom>}) : c'est la plateforme
 * qui la lit dans le stockage du locataire, ses clés S3 ne quittent jamais le cluster (ADR 0025, 0027
 * M9). Aucune identité, aucun secret : ce qui en exige un est refusé en le nommant.</p>
 */
@Slf4j
public class EdgeRunSpecBuilder {

    /** Le répertoire où l'agent monte {@code files} (§4.1). */
    public static final String FILES_ROOT = "/graal";
    /** Le {@code /workspace} des gabarits, sur un device : sous les fichiers de la spec. */
    public static final String WORKSPACE = FILES_ROOT + "/workspace";

    static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final FreemarkerRenderer renderer;
    private final RuntimeImageAdapter images;
    private final LibraryManagerInputPort libraries;
    private final EdgeSettings settings;

    public EdgeRunSpecBuilder(FreemarkerRenderer renderer, RuntimeImageAdapter images, LibraryManagerInputPort libraries, EdgeSettings settings) {
        this.renderer = renderer;
        this.images = images;
        this.libraries = libraries;
        this.settings = settings;
    }

    /** Le type edge d'un job, ou {@code null} s'il n'a pas de chemin sur un device. */
    public static String typeOf(Options options) {
        if (options instanceof PythonOptions) {
            return "python";
        } else if (options instanceof BashOptions) {
            return "bash";
        } else if (options instanceof NotebookOptions) {
            return "notebook";
        } else if (options instanceof DockerOptions) {
            return "docker";
        }
        return null;
    }

    /** {@code service} pour un job docker continu, {@code batch} sinon. */
    public static String modeOf(Job job) {
        return job.isContinuous() && job.getOptions() instanceof DockerOptions ? "service" : "batch";
    }

    /**
     * Ce qui ne part pas vers un device agent, sans rien lire : le type, la continuité, le GPU,
     * l'identité, les secrets et les identifiants de registre (ADR 0085 §6 : aucune identité en v1).
     */
    public static Optional<RuntimeException> refusal(Device device, Job job) {
        String id = device.getId();
        Options options = job.getOptions();
        String type = typeOf(options);
        if (type == null) {
            return Optional.of(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(id,
                    "this job is of type " + (options == null ? "none" : options.getClass().getSimpleName().replace("Options", "").toLowerCase(java.util.Locale.ROOT))));
        }
        if (job.isContinuous() && !"docker".equals(type)) {
            return Optional.of(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(id,
                    "a continuous job runs on a device as a docker service only (got " + type + ")"));
        }
        if (options.isGpu()) {
            return Optional.of(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(id, "GPU jobs are not supported by the edge agent v1"));
        }
        if (StringUtils.isNotBlank(job.getIdentityId())) {
            return Optional.of(StandardErrorCodes.DEVICE_IDENTITY_UNSUPPORTED.wrapAsException(id,
                    "the job carries the identity " + job.getIdentityId() + " (remove it, or run the job on an infrastructure)"));
        }
        if (job.getSecrets() != null && !job.getSecrets().isEmpty()) {
            return Optional.of(StandardErrorCodes.DEVICE_IDENTITY_UNSUPPORTED.wrapAsException(id, "the job references platform secrets"));
        }
        if (options.getConnectionBindings() != null && !options.getConnectionBindings().isEmpty()) {
            // ADR 0109 : les identifiants d'une connexion liée ne partent jamais vers un device (ADR 0027).
            return Optional.of(StandardErrorCodes.DEVICE_IDENTITY_UNSUPPORTED.wrapAsException(id, "the job binds data connections (connection_bindings)"));
        }
        if (options instanceof DockerOptions docker && StringUtils.isNotBlank(docker.getCredentials())) {
            return Optional.of(StandardErrorCodes.DEVICE_IDENTITY_UNSUPPORTED.wrapAsException(id, "the docker job carries registry credentials"));
        }
        if (options instanceof DockerOptions docker && docker.getInitSteps() != null && !docker.getInitSteps().isEmpty()) {
            // init_steps (2026-10-26) : des init-containers d'un pod ; l'agent edge v1 lance un seul conteneur.
            return Optional.of(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(id, "a docker job with init_steps cannot run on a device"));
        }
        if (options instanceof DockerOptions docker && StringUtils.isBlank(docker.getCommand())
                && ((job.getParameters() != null && !job.getParameters().isEmpty()))) {
            return Optional.of(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(id,
                    "a docker job with parameters needs a command on a device (the edge spec has no args)"));
        }
        if (options.getEnv() != null) {
            for (String name : options.getEnv().keySet()) {
                if (name == null || !ENV_NAME.matcher(name).matches() || name.startsWith("GRAAL_EDGE_")) {
                    return Optional.of(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                            "environment variable '" + name + "' cannot travel to an edge device ([A-Za-z_][A-Za-z0-9_]*, never GRAAL_EDGE_*)"));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * La spec du run (ordre des champs stable). Lit les bibliothèques fichier du job, hors boucle
     * d'événements, en s'arrêtant dès que le plafond {@link EdgeSettings#maxMessageBytes()} est dépassé.
     */
    public Mono<Map<String, Object>> build(Tenant tenant, Device device, Job job, JobRun run, Map<String, InstanceType> instanceTypes) {
        Optional<RuntimeException> refused = refusal(device, job);
        if (refused.isPresent()) {
            return Mono.error(refused.get());
        }
        if (job.getOptions() instanceof DockerOptions docker && StringUtils.isBlank(docker.getCommand())
                && run.getParameters() != null && !run.getParameters().isEmpty()) {
            return Mono.error(StandardErrorCodes.DEVICE_JOB_TYPE_UNSUPPORTED.wrapAsException(device.getId(),
                    "a docker job with parameters needs a command on a device (the edge spec has no args)"));
        }
        return Blocking.call(() -> this.images.resolve(job))
                .flatMap(image -> workspaceFiles(tenant, device, job)
                        .flatMap(files -> Blocking.call(() -> spec(tenant, device, job, run, instanceTypes, image, files))));
    }

    private Mono<List<Map<String, Object>>> workspaceFiles(Tenant tenant, Device device, Job job) {
        List<FileLibrary> fileLibraries = new ArrayList<>();
        for (Library library : job.getLibraries() == null ? List.<Library>of() : job.getLibraries()) {
            if (library instanceof FileLibrary file && StringUtils.isNotBlank(file.getKey())) {
                fileLibraries.add(file);
            }
        }
        if (fileLibraries.isEmpty()) {
            return Mono.just(List.of());
        }
        AtomicLong total = new AtomicLong();
        long cap = this.settings.maxMessageBytes();
        return Flux.fromIterable(fileLibraries)
                .concatMap(library -> this.libraries.findMetadataForId(tenant, library.getKey())
                        .switchIfEmpty(Mono.error(() -> StandardErrorCodes.LIBRARY_NOT_FOUND.wrapAsException(library.getKey())))
                        .flatMap(metadata -> {
                            String name = metadata.getFilename();
                            if (name == null || !FILE_NAME.matcher(name).matches() || name.equals(".") || name.equals("..")) {
                                return Mono.error(StandardErrorCodes.INVALID_DEFINITION.wrapAsException(
                                        "library file name '" + name + "' cannot travel to an edge device: [A-Za-z0-9._-]{1,128} only"));
                            }
                            return this.libraries.downloadLibrary(tenant, library.getKey())
                                    .flatMap(blob -> read(blob, total, cap, device))
                                    .map(bytes -> {
                                        Map<String, Object> file = new LinkedHashMap<>();
                                        file.put("path", "workspace/" + name);
                                        file.put("mode", "0644");
                                        file.put("content_b64", Base64.getEncoder().encodeToString(bytes));
                                        return file;
                                    });
                        }))
                .collectList();
    }

    private static Mono<byte[]> read(Blob blob, AtomicLong total, long cap, Device device) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        return blob.toDataBuffer()
                .handle((buffer, sink) -> {
                    try {
                        int n = buffer.readableByteCount();
                        if (total.addAndGet(n) > cap) {
                            sink.error(StandardErrorCodes.DEVICE_SPEC_TOO_LARGE.wrapAsException(device.getId(), "more than " + cap, cap));
                            return;
                        }
                        byte[] chunk = new byte[n];
                        buffer.read(chunk);
                        out.writeBytes(chunk);
                        sink.next(n);
                    } finally {
                        DataBufferUtils.release(buffer);
                    }
                })
                .then(Mono.fromSupplier(out::toByteArray));
    }

    Map<String, Object> spec(Tenant tenant, Device device, Job job, JobRun run, Map<String, InstanceType> instanceTypes,
                             String image, List<Map<String, Object>> workspace) {
        String type = typeOf(job.getOptions());
        String mode = modeOf(job);
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("type", type);
        spec.put("mode", mode);
        spec.put("image", image);

        List<Map<String, Object>> files = new ArrayList<>();
        if ("docker".equals(type)) {
            DockerOptions docker = (DockerOptions) job.getOptions();
            if (StringUtils.isNotBlank(docker.getCommand())) {
                // Comme job.yaml.ftl : le programme de l'utilisateur, dans SON image, exécuté par conception ;
                // les paramètres du job et du run en arguments positionnels.
                List<String> command = new ArrayList<>(List.of("/bin/sh", "-c", docker.getCommand(), "graal-docker"));
                command.addAll(parameters(job, run));
                spec.put("command", command);
            } else {
                spec.put("command", List.of());
            }
        } else {
            files.add(file("run.sh", "0755", render(tenant, job, run, type)));
            spec.put("command", List.of("/bin/bash", FILES_ROOT + "/run.sh"));
        }
        spec.put("env", env(tenant, device, job, run, type));
        files.addAll(workspace);
        spec.put("files", files);
        resources(job, run, instanceTypes).ifPresent(r -> spec.put("resources", r));
        List<Map<String, Object>> ports = ports(job);
        if (!ports.isEmpty()) {
            spec.put("ports", ports);
        }
        if ("batch".equals(mode) && job.getTimeoutSeconds() != null && job.getTimeoutSeconds() > 0) {
            spec.put("timeout_s", job.getTimeoutSeconds());
        }
        return spec;
    }

    private static List<String> parameters(Job job, JobRun run) {
        List<String> out = new ArrayList<>();
        if (job.getParameters() != null) {
            out.addAll(job.getParameters());
        }
        if (run.getParameters() != null) {
            out.addAll(run.getParameters());
        }
        return out;
    }

    /** Le {@code run.sh} des gabarits existants, {@code /workspace} remplacé par celui du device. */
    String render(Tenant tenant, Job job, JobRun run, String type) {
        if (job.getMetadata() == null) {
            job.setMetadata(new Metadata());
        }
        Map<String, Object> model = new HashMap<>();
        model.put("tenant", tenant);
        model.put("job", job);
        model.put("run", run);
        model.put("workspaceDir", WORKSPACE);
        LogicalDate.of(run).ifPresent(d -> model.put("logicalDate", d));
        RunAttempt.attempt(run).ifPresent(a -> model.put("attempt", a));
        if (job.getOptions() instanceof NotebookOptions notebook) {
            model.putAll(NotebookRunModel.of(notebook));
        }
        return this.renderer.renderFromTemplateAsString(type + ".run.sh.ftl", model);
    }

    private static Map<String, Object> file(String path, String mode, String content) {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("path", path);
        file.put("mode", mode);
        file.put("content_b64", Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
        return file;
    }

    private static Map<String, String> env(Tenant tenant, Device device, Job job, JobRun run, String type) {
        Map<String, String> env = new TreeMap<>();
        if (job.getOptions().getEnv() != null) {
            job.getOptions().getEnv().forEach((k, v) -> env.put(k, v == null ? "" : v));
        }
        if ("python".equals(type) || "notebook".equals(type)) {
            // Racine en lecture seule sur le device (gabarit PSA de l'agent), /tmp seul inscriptible : pip y
            // installe les dépendances du run (requirements.txt, roues de la bibliothèque).
            env.putIfAbsent("HOME", "/tmp");
            env.putIfAbsent("PIP_TARGET", "/tmp/graal-pip");
            env.putIfAbsent("PYTHONPATH", "/tmp/graal-pip");
            env.putIfAbsent("PIP_DISABLE_PIP_VERSION_CHECK", "1");
        }
        // Les variables de la plateforme gagnent, comme dans job.yaml.ftl.
        env.put("GRAAL_TENANT", tenant.getId());
        env.put("GRAAL_PROJECT", job.getProjectId());
        env.put("GRAAL_JOB", job.getId());
        env.put("GRAAL_RUN", run.getId());
        env.put("GRAAL_DEVICE", device.getId());
        LogicalDate.of(run).ifPresent(d -> env.put(LogicalDate.ENV, d));
        RunAttempt.attempt(run).ifPresent(a -> env.put(RunAttempt.ATTEMPT_ENV, String.valueOf(a)));
        RunAttempt.workflowRun(run).ifPresent(w -> env.put(RunAttempt.WORKFLOW_RUN_ENV, w));
        TriggerContext.trigger(run).ifPresent(t -> env.put(TriggerContext.TRIGGER_ENV, t));
        TriggerContext.event(run).ifPresent(t -> env.put(TriggerContext.EVENT_ENV, t));
        env.values().removeIf(v -> v == null);
        return env;
    }

    private static Optional<Map<String, Object>> resources(Job job, JobRun run, Map<String, InstanceType> instanceTypes) {
        String name = StringUtils.isNotBlank(run.getInstanceType()) ? run.getInstanceType().trim() : job.getOptions().getInstanceType();
        InstanceType type = name == null || instanceTypes == null ? null : instanceTypes.get(name);
        if (type == null) {
            return Optional.empty();
        }
        Map<String, Object> resources = new LinkedHashMap<>();
        if (type.getCpus() > 0) {
            resources.put("cpu", Math.max(1, Math.round(type.getCpus() * 1000)) + "m");
        }
        if (type.getMemory() != null && type.getMemory().toMegabytes() > 0) {
            resources.put("memory", type.getMemory().toMegabytes() + "Mi");
        }
        return resources.isEmpty() ? Optional.empty() : Optional.of(resources);
    }

    private static List<Map<String, Object>> ports(Job job) {
        if (!(job.getOptions() instanceof DockerOptions docker) || StringUtils.isBlank(docker.getPort())) {
            return List.of();
        }
        try {
            int port = Integer.parseInt(docker.getPort().trim());
            if (port < 1 || port > 65535) {
                return List.of();
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", "http");
            entry.put("port", port);
            return List.of(entry);
        } catch (NumberFormatException e) {
            log.warn("Job docker {} : port '{}' illisible, non déclaré au device", job.getId(), docker.getPort());
            return List.of();
        }
    }
}

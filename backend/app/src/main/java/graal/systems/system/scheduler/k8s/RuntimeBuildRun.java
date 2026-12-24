package graal.systems.system.scheduler.k8s;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.Tenant;
import graal.systems.system.Dependency;
import graal.systems.system.JobRun;
import graal.systems.system.RuntimeBuilds;
import graal.systems.system.StandardErrorCodes;
import graal.systems.system.TenantImages;
import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The model of a runtime image BUILD run (ADR 0097), recomputed by the scheduler at launch:
 * the specification put in the run by the domain ({@link RuntimeBuilds#RUN_METADATA}) is only believed after
 * being checked against what is authoritative here — the image table (the database), the TENANT metadata (the
 * destination repository), the platform configuration (the package index). Without Spring, for tests.
 *
 * <p>The rendered pod ({@code runtime-build.yaml.ftl}) has two containers, and the separation is the
 * security:</p>
 * <ol>
 *   <li>{@code install} (init, the BASE image itself, tenant code): {@code pip install --user
 *       --only-binary=:all:} into {@code /layer}, PYTHONUSERBASE moved; no Secret, no token;</li>
 *   <li>{@code <key>-driver} (the platform's tool, {@code image-builder}): archives {@code /layer}, then
 *       {@code crane append} onto the base and push; IT ALONE mounts the push credential (the key
 *       {@value #AUTH_KEY} of the run's Secret, as {@code config.json}), and publishes the digest through
 *       {@code GRAAL_RUN_RESULTS}.</li>
 * </ol>
 */
final class RuntimeBuildRun {

    /** The key of the FreeMarker model. */
    static final String MODEL = "runtimeBuild";
    /** The key of the run's Secret that carries the push {@code config.json} (ADR 0025: Secret owned by the Job). */
    static final String AUTH_KEY = "GRAAL_REGISTRY_AUTH";

    /** The platform configuration ({@code graal.runtime.build.*}). */
    record Settings(String pipIndexUrl, List<String> bases, String platform, String layerSizeLimit, List<String> insecureRegistries) {

        static Settings of(String pipIndexUrl, String bases, String platform, String layerSizeLimit, String insecureRegistries) {
            return new Settings(StringUtils.trimToEmpty(pipIndexUrl), split(bases),
                    StringUtils.defaultIfBlank(platform, "linux/amd64").strip(),
                    StringUtils.defaultIfBlank(layerSizeLimit, "4Gi").strip(), split(insecureRegistries));
        }

        private static List<String> split(String value) {
            return value == null ? List.of() : Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        }
    }

    private RuntimeBuildRun() {
    }

    /**
     * The template's model, or explicit 400 {@code RUNTIME_BUILD_INVALID} / 501. It trusts the run's
     * specification only for what the run cannot forge: every field is cross-checked.
     */
    static Map<String, Object> model(Tenant tenant, JobRun run, Settings settings, RuntimeImageResolver resolver) {
        Map<String, Object> spec = RuntimeBuilds.specOf(run).orElseThrow(() ->
                StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("run " + run.getId() + " carries no runtime_build specification"));
        if (settings.pipIndexUrl().isEmpty()) {
            throw new graal.systems.core.FeatureDisabledException(graal.systems.system.RuntimeOptions.BUILD_FEATURE);
        }
        String base = text(spec, "base");
        if (!settings.bases().contains(base)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("base " + base + " is not a platform base");
        }
        String baseImage = resolver.require(base);
        if (!baseImage.equals(text(spec, RuntimeBuilds.SPEC_BASE_IMAGE))) {
            // The table changed between the launch and the rendering: we build on the base from the TABLE, and say so.
            org.slf4j.LoggerFactory.getLogger(RuntimeBuildRun.class)
                    .info("Build {}: base {} reread from the table ({}), the specification carried {}", run.getId(), base, baseImage,
                            text(spec, RuntimeBuilds.SPEC_BASE_IMAGE));
        }
        String repository = RuntimeBuilds.repository(tenant).orElseThrow(() ->
                new graal.systems.core.FeatureDisabledException(graal.systems.system.RuntimeOptions.BUILD_FEATURE));
        String targetRepository = RuntimeBuilds.target(repository, text(spec, "runtime_id"));
        if (!targetRepository.equals(text(spec, RuntimeBuilds.SPEC_TARGET_REPOSITORY)) || !RuntimeBuilds.isRepository(targetRepository)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("the target repository of run " + run.getId()
                    + " is not the repository of the tenant (" + RuntimeBuilds.KEY_REPOSITORY + ")");
        }
        List<String> requirements = requirements(spec);
        String registry = TenantImages.registryOf(targetRepository);
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("baseImage", baseImage);
        model.put("baseRegistry", TenantImages.registryOf(baseImage));
        model.put("target", RuntimeBuilds.tagged(targetRepository, run.getId()));
        model.put("targetRepository", targetRepository);
        model.put("registry", registry);
        model.put("requirements", String.join("\n", requirements) + "\n");
        model.put("requirementCount", requirements.size());
        model.put("pipIndexUrl", settings.pipIndexUrl());
        model.put("pipTrustedHost", settings.pipIndexUrl().startsWith("http://") ? hostOf(settings.pipIndexUrl()) : "");
        model.put("platform", settings.platform());
        model.put("layerSizeLimit", settings.layerSizeLimit());
        model.put("insecure", settings.insecureRegistries().contains(registry));
        model.put("tenantId", tenant.getId());
        model.put("runtimeId", text(spec, "runtime_id"));
        model.put("versionId", text(spec, "version_id"));
        return model;
    }

    /** The {@code name==version} lines of the specification, revalidated (no pip option gets through). */
    @SuppressWarnings("unchecked")
    static List<String> requirements(Map<String, Object> spec) {
        Object raw = spec.get(RuntimeBuilds.SPEC_REQUIREMENTS);
        if (!(raw instanceof List<?> lines)) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("no requirements in the runtime_build specification");
        }
        List<Dependency> dependencies = new ArrayList<>();
        for (Object line : lines) {
            String text = String.valueOf(line);
            int eq = text.indexOf("==");
            Dependency d = new Dependency();
            d.setReference(eq < 0 ? text : text.substring(0, eq));
            d.setVersion(eq < 0 ? "" : text.substring(eq + 2));
            dependencies.add(d);
        }
        return RuntimeBuilds.requirements(dependencies);
    }

    /** {@code host:port} of the destination registry, base registry and index: the run's egress, nothing else. */
    static Set<String> destinations(Map<String, Object> model) {
        Set<String> destinations = new LinkedHashSet<>();
        boolean insecure = Boolean.TRUE.equals(model.get("insecure"));
        destinations.add(hostPort(String.valueOf(model.get("registry")), insecure ? 80 : 443));
        destinations.add(hostPort(String.valueOf(model.get("baseRegistry")), 443));
        URI index = URI.create(String.valueOf(model.get("pipIndexUrl")));
        destinations.add(index.getHost() + ":" + (index.getPort() > 0 ? index.getPort() : "https".equalsIgnoreCase(index.getScheme()) ? 443 : 80));
        return destinations;
    }

    /** The host names (without port) of the destinations: the run's CiliumNetworkPolicy opens them on 443. */
    static List<String> fqdns(Set<String> destinations) {
        return destinations.stream().filter(d -> d.endsWith(":443")).map(d -> d.substring(0, d.lastIndexOf(':')))
                .filter(h -> !h.matches("[0-9.]+") && h.contains(".")).distinct().toList();
    }

    private static String hostPort(String registry, int defaultPort) {
        int colon = registry.lastIndexOf(':');
        return colon > 0 ? registry : registry + ":" + defaultPort;
    }

    private static String hostOf(String url) {
        return Optional.ofNullable(URI.create(url).getHost()).orElse("");
    }

    private static String text(Map<String, Object> spec, String key) {
        Object value = spec.get(key);
        if (!(value instanceof String s) || s.isBlank()) {
            throw StandardErrorCodes.RUNTIME_BUILD_INVALID.wrapAsException("the runtime_build specification has no " + key);
        }
        return s;
    }
}

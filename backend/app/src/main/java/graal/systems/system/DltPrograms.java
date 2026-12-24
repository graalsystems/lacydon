package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The rules of a {@code dlt} job (ADR 0110), checked at creation and update of the job (400
 * {@code INVALID_DEFINITION}, named field) — everything that would make the run fail in its pod is refused HERE:
 * <ul>
 *   <li>a repository ({@code options.repository}) under the rules of {@link GitRepositories}; its {@code
 *   path} is
 *       moot (the working directory is {@code project_dir});</li>
 *   <li>{@code project_dir} and {@code python_path}: paths RELATIVE to the repository, made of {@code
 *   [A-Za-z0-9._/-]}
 *       (no {@code :}, which would cut the {@code PYTHONPATH}, no blank), without a {@code ..} segment or a
 *       leading
 *       {@code -};</li>
 *   <li>exactly one entry point: {@code module} (dotted Python name) OR {@code file} (a {@code .py} relative to
 *       {@code project_dir}, same characters);</li>
 *   <li>{@code parameters}: {@value #MAX_PARAMETERS} at most, {@value #MAX_PARAMETER_BYTES} bytes each, without
 *       a null character (passed through {@code shq}, never interpreted);</li>
 *   <li>{@code pipeline_name}: the name of a dlt pipeline ({@code [A-Za-z0-9_][A-Za-z0-9_.-]*}, 100 at
 *   most).</li>
 * </ul>
 * None of these values is interpreted by a shell: {@code dlt.run.sh.ftl} passes them all through {@code shq}.
 */
public final class DltPrograms {

    static final int MAX_PARAMETERS = 100;
    static final int MAX_PARAMETER_BYTES = 4096;
    private static final Pattern PATH = Pattern.compile("[A-Za-z0-9._][A-Za-z0-9._/-]{0,254}");
    private static final Pattern MODULE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*){0,30}");
    private static final Pattern PIPELINE = Pattern.compile("[A-Za-z0-9_][A-Za-z0-9_.-]{0,99}");

    private DltPrograms() {
    }

    public static void check(DltOptions options) {
        GitLibrary repository = options.getRepository();
        if (repository == null) {
            throw GitRepositories.invalid("options.repository: the git repository of the pipeline is required (url https://…)");
        }
        GitRepositories.check("options.repository", repository);
        if (!GitRepositories.isBlank(repository.getPath())) {
            throw GitRepositories.invalid("options.repository.path: not applicable to a dlt job, the working directory"
                    + " in the repository is options.project_dir");
        }
        checkPath("options.project_dir", options.getProjectDir());
        checkPath("options.python_path", options.getPythonPath());
        boolean module = !GitRepositories.isBlank(options.getModule());
        boolean file = !GitRepositories.isBlank(options.getFile());
        if (module == file) {
            throw GitRepositories.invalid("options.module, options.file: one entry point, and only one — a module"
                    + " (python -m) or a .py file relative to project_dir");
        }
        if (module && (options.getModule().length() > 255 || !MODULE.matcher(options.getModule()).matches())) {
            throw GitRepositories.invalid("options.module: a dotted Python module name (e.g. pipelines.entra), got "
                    + GitRepositories.abbreviate(options.getModule()));
        }
        if (file) {
            checkPath("options.file", options.getFile());
            if (!options.getFile().endsWith(".py")) {
                throw GitRepositories.invalid("options.file: a .py file, got " + GitRepositories.abbreviate(options.getFile()));
            }
        }
        List<String> parameters = options.getParameters();
        if (parameters != null) {
            if (parameters.size() > MAX_PARAMETERS) {
                throw GitRepositories.invalid("options.parameters: at most " + MAX_PARAMETERS + " parameters, got "
                        + parameters.size());
            }
            for (int i = 0; i < parameters.size(); i++) {
                String p = parameters.get(i);
                if (p == null || p.indexOf('\0') >= 0 || p.getBytes(StandardCharsets.UTF_8).length > MAX_PARAMETER_BYTES) {
                    throw GitRepositories.invalid("options.parameters[" + i + "]: a value of at most " + MAX_PARAMETER_BYTES
                            + " bytes, without a null character");
                }
            }
        }
        if (!GitRepositories.isBlank(options.getPipelineName()) && !PIPELINE.matcher(options.getPipelineName()).matches()) {
            throw GitRepositories.invalid("options.pipeline_name: the name of a dlt pipeline (letters, digits, _ . -,"
                    + " at most 100), got " + GitRepositories.abbreviate(options.getPipelineName()));
        }
    }

    private static void checkPath(String field, String path) {
        if (GitRepositories.isBlank(path)) {
            return;
        }
        GitRepositories.relativePath(field, path);
        if (!PATH.matcher(path).matches()) {
            throw GitRepositories.invalid(field + ": a path relative to the repository made of letters, digits, . _ / -"
                    + " (no whitespace and no :), got " + GitRepositories.abbreviate(path));
        }
    }
}

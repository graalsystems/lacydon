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
 * Les règles d'un job {@code dlt} (ADR 0110), vérifiées à la création et à la mise à jour du job (400
 * {@code INVALID_DEFINITION}, champ nommé) — tout ce qui ferait échouer le run dans son pod est refusé ICI :
 * <ul>
 *   <li>un dépôt ({@code options.repository}) aux règles de {@link GitRepositories} ; son {@code path} est sans
 *       objet (le répertoire de travail est {@code project_dir}) ;</li>
 *   <li>{@code project_dir} et {@code python_path} : des chemins RELATIFS au dépôt, faits de {@code [A-Za-z0-9._/-]}
 *       (ni {@code :}, qui couperait le {@code PYTHONPATH}, ni blanc), sans segment {@code ..} ni {@code -} en tête ;</li>
 *   <li>exactement un point d'entrée : {@code module} (nom pointé Python) OU {@code file} (un {@code .py} relatif à
 *       {@code project_dir}, mêmes caractères) ;</li>
 *   <li>{@code parameters} : {@value #MAX_PARAMETERS} au plus, {@value #MAX_PARAMETER_BYTES} octets chacun, sans
 *       caractère nul (passés par {@code shq}, jamais interprétés) ;</li>
 *   <li>{@code pipeline_name} : le nom d'un pipeline dlt ({@code [A-Za-z0-9_][A-Za-z0-9_.-]*}, 100 au plus).</li>
 * </ul>
 * Aucune de ces valeurs n'est interprétée par un shell : {@code dlt.run.sh.ftl} les passe toutes par {@code shq}.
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
            throw GitRepositories.invalid("options.repository : le dépôt git du pipeline est obligatoire (url https://…)");
        }
        GitRepositories.check("options.repository", repository);
        if (!GitRepositories.isBlank(repository.getPath())) {
            throw GitRepositories.invalid("options.repository.path : sans objet pour un job dlt, le répertoire de travail"
                    + " dans le dépôt est options.project_dir");
        }
        checkPath("options.project_dir", options.getProjectDir());
        checkPath("options.python_path", options.getPythonPath());
        boolean module = !GitRepositories.isBlank(options.getModule());
        boolean file = !GitRepositories.isBlank(options.getFile());
        if (module == file) {
            throw GitRepositories.invalid("options.module, options.file : un point d'entrée, et un seul — un module"
                    + " (python -m) ou un fichier .py relatif à project_dir");
        }
        if (module && (options.getModule().length() > 255 || !MODULE.matcher(options.getModule()).matches())) {
            throw GitRepositories.invalid("options.module : un nom de module Python pointé (ex. pipelines.entra), reçu "
                    + GitRepositories.abbreviate(options.getModule()));
        }
        if (file) {
            checkPath("options.file", options.getFile());
            if (!options.getFile().endsWith(".py")) {
                throw GitRepositories.invalid("options.file : un fichier .py, reçu " + GitRepositories.abbreviate(options.getFile()));
            }
        }
        List<String> parameters = options.getParameters();
        if (parameters != null) {
            if (parameters.size() > MAX_PARAMETERS) {
                throw GitRepositories.invalid("options.parameters : " + MAX_PARAMETERS + " paramètres au plus, reçu "
                        + parameters.size());
            }
            for (int i = 0; i < parameters.size(); i++) {
                String p = parameters.get(i);
                if (p == null || p.indexOf('\0') >= 0 || p.getBytes(StandardCharsets.UTF_8).length > MAX_PARAMETER_BYTES) {
                    throw GitRepositories.invalid("options.parameters[" + i + "] : une valeur de " + MAX_PARAMETER_BYTES
                            + " octets au plus, sans caractère nul");
                }
            }
        }
        if (!GitRepositories.isBlank(options.getPipelineName()) && !PIPELINE.matcher(options.getPipelineName()).matches()) {
            throw GitRepositories.invalid("options.pipeline_name : le nom d'un pipeline dlt (lettres, chiffres, _ . -,"
                    + " 100 au plus), reçu " + GitRepositories.abbreviate(options.getPipelineName()));
        }
    }

    private static void checkPath(String field, String path) {
        if (GitRepositories.isBlank(path)) {
            return;
        }
        GitRepositories.relativePath(field, path);
        if (!PATH.matcher(path).matches()) {
            throw GitRepositories.invalid(field + " : un chemin relatif au dépôt fait de lettres, chiffres, . _ / -"
                    + " (ni blanc ni :), reçu " + GitRepositories.abbreviate(path));
        }
    }
}

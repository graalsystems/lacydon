package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.InternalException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ADR 0110: the rules of a {@code dlt} job, refused with a 400 INVALID_DEFINITION that names the field. */
class DltProgramsTest {

    private static DltOptions options(Consumer<DltOptions> setup) {
        DltOptions o = new DltOptions();
        GitLibrary repository = new GitLibrary();
        repository.setUrl("https://git.example.com/data/client360.git");
        repository.setRevision("main");
        o.setRepository(repository);
        o.setProjectDir("extract");
        o.setPythonPath("extract/src");
        o.setModule("pipelines.entra");
        setup.accept(o);
        return o;
    }

    private static void refused(DltOptions o, String field) {
        assertThatThrownBy(() -> DltPrograms.check(o)).isInstanceOf(InternalException.class)
                .hasMessageContaining("INVALID_DEFINITION").hasMessageContaining(field);
    }

    @Test
    @DisplayName("valid: module with parameters; file without project_dir; private repository; pipeline_name")
    void validJobs() {
        assertThatCode(() -> DltPrograms.check(options(o -> o.setParameters(List.of("--since", "2026-11-01 00:00")))))
                .doesNotThrowAnyException();
        assertThatCode(() -> DltPrograms.check(options(o -> {
            o.setModule(null);
            o.setProjectDir(null);
            o.setPythonPath(null);
            o.setFile("pipelines/entra_pipeline.py");
        }))).doesNotThrowAnyException();
        assertThatCode(() -> DltPrograms.check(options(o -> {
            o.getRepository().setUsername("graal-ci");
            o.getRepository().setPassword("a password with spaces and 'apostrophes'");
            o.getRepository().setRevision("3f1c2a7d9e0b4c6a8f2e1d0c9b8a7f6e5d4c3b2a");
            o.setPipelineName("entra_users.v2");
        }))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("the repository: mandatory, https without credentials in the URL, revision without a leading -, path without an object")
    void theRepository() {
        refused(options(o -> o.setRepository(null)), "options.repository");
        refused(options(o -> o.getRepository().setUrl("git@github.com:org/repo.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setUrl("file:///etc")), "options.repository.url");
        refused(options(o -> o.getRepository().setUrl("https://user:secret@git.example.com/r.git")), "options.repository.url");
        refused(options(o -> o.getRepository().setRevision("--upload-pack=x")), "options.repository.revision");
        refused(options(o -> o.getRepository().setPath("extract")), "options.repository.path");
        refused(options(o -> o.getRepository().setUsername("-x")), "options.repository.username");
        refused(options(o -> o.getRepository().setPassword("a\0b")), "options.repository.password");
    }

    @ParameterizedTest(name = "project_dir {0}: refused")
    @ValueSource(strings = {"/etc", "../other", "a/../../b", "-x", "a b", "a:b", "src\\x", "a\nb"})
    void unsafeDirectories(String path) {
        refused(options(o -> o.setProjectDir(path)), "options.project_dir");
        refused(options(o -> o.setPythonPath(path)), "options.python_path");
    }

    @Test
    @DisplayName("one entry point, and only one: dotted module OR relative .py file")
    void exactlyOneEntryPoint() {
        refused(options(o -> o.setModule(null)), "options.module, options.file");
        refused(options(o -> o.setFile("main.py")), "options.module, options.file");
        refused(options(o -> o.setModule("pipelines.entra; rm -rf /")), "options.module");
        refused(options(o -> o.setModule("-c")), "options.module");
        refused(options(o -> {
            o.setModule(null);
            o.setFile("main.sh");
        }), "options.file");
        refused(options(o -> {
            o.setModule(null);
            o.setFile("../main.py");
        }), "options.file");
    }

    @Test
    @DisplayName("parameters and pipeline name bounded")
    void boundedParametersAndPipelineName() {
        refused(options(o -> o.setParameters(Collections.nCopies(DltPrograms.MAX_PARAMETERS + 1, "x"))), "options.parameters");
        refused(options(o -> o.setParameters(List.of("ok", "a\0b"))), "options.parameters[1]");
        List<String> withNull = new ArrayList<>();
        withNull.add(null);
        refused(options(o -> o.setParameters(withNull)), "options.parameters[0]");
        refused(options(o -> o.setParameters(List.of("x".repeat(DltPrograms.MAX_PARAMETER_BYTES + 1)))), "options.parameters[0]");
        refused(options(o -> o.setPipelineName("a b")), "options.pipeline_name");
        refused(options(o -> o.setPipelineName("x".repeat(101))), "options.pipeline_name");
    }

    @Test
    @DisplayName("the git password of a dlt job follows the sealing rules of SAS projects (GitRepositories)")
    void thePasswordIsTheJobOne() {
        DltOptions o = options(x -> x.getRepository().setPassword("secret"));
        assertThat(GitRepositories.password(o)).contains("secret");
        assertThat(GitRepositories.of(o)).containsSame(o.getRepository());
        assertThat(GitRepositories.password(options(x -> x.getRepository().setPassword("")))).isEmpty();
        assertThat(GitRepositories.passwordKey("job-1")).isEqualTo(SasPrograms.gitPasswordKey("job-1"));
    }
}

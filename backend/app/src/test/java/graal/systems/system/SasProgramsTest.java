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

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Les règles d'un job {@code sas} (programme en ligne ou projet), refusées en 400 INVALID_DEFINITION nommé. */
class SasProgramsTest {

    private static SASOptions options(Consumer<SASOptions> setup) {
        SASOptions o = new SASOptions();
        setup.accept(o);
        return o;
    }

    private static FileLibrary archive(String key) {
        FileLibrary l = new FileLibrary();
        l.setKey(key);
        return l;
    }

    private static GitLibrary repository(String url) {
        GitLibrary g = new GitLibrary();
        g.setUrl(url);
        return g;
    }

    private static void refused(SASOptions o, String field) {
        assertThatThrownBy(() -> SasPrograms.check(o)).isInstanceOf(InternalException.class)
                .hasMessageContaining("INVALID_DEFINITION").hasMessageContaining(field);
    }

    @Test
    @DisplayName("valides : lignes seules ; programme seul (bibliothèques du run) ; archive + programme + autoexec + output ; dépôt git complet")
    void validJobs() {
        assertThatCode(() -> SasPrograms.check(options(o -> o.setLines(List.of("data a; x=1; run;"))))).doesNotThrowAnyException();
        assertThatCode(() -> SasPrograms.check(options(o -> o.setProgram("croissance.sas")))).doesNotThrowAnyException();
        assertThatCode(() -> SasPrograms.check(options(o -> {
            o.setLines(List.of("%let annee = 2025;"));
            o.setProgram("programmes/Rapport Énergie.SAS");
            o.setArchive(archive("lib-key"));
            o.setOutput("s3://energie-demo/rapports/énergie_2025");
        }))).doesNotThrowAnyException();
        assertThatCode(() -> SasPrograms.check(options(o -> {
            o.setProgram("main.sas");
            GitLibrary g = repository("https://git.example:8443/equipe/sas.git");
            g.setRevision("0123456789abcdef0123456789abcdef01234567");
            g.setPath("projet/sas");
            g.setUsername("lecteur@example.org");
            g.setPassword("jeton factice avec blancs");
            o.setRepository(g);
            o.setOutput("s3://energie-demo");
        }))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("ni lignes ni programme, ou des lignes blanches seulement : refusé")
    void emptyProgram() {
        refused(options(o -> { }), "options.lines, options.program");
        refused(options(o -> o.setLines(List.of(" ", ""))), "options.lines, options.program");
        refused(options(o -> {
            o.setLines(List.of("x".repeat(SasPrograms.MAX_BYTES)));
            o.setProgram("main.sas");
        }), "options.lines");
    }

    @ParameterizedTest(name = "programme {0}")
    @ValueSource(strings = {"/etc/passwd.sas", "../hors.sas", "a/../../b.sas", "-x.sas", "--autoexec=/x.sas", "a\\b.sas",
            "C:/x.sas", "ligne\nsuivante.sas", "rapport.txt", "rapport"})
    @DisplayName("programme principal hors du projet, option déguisée ou pas un .sas : refusé")
    void unsafeProgram(String program) {
        refused(options(o -> o.setProgram(program)), "options.program");
    }

    @Test
    @DisplayName("archive ET dépôt, ou archive sans clé : refusé")
    void archiveAndRepository() {
        refused(options(o -> {
            o.setProgram("main.sas");
            o.setArchive(archive("k"));
            o.setRepository(repository("https://git.example/a.git"));
        }), "options.archive, options.repository");
        refused(options(o -> {
            o.setProgram("main.sas");
            o.setArchive(archive(" "));
        }), "options.archive.key");
    }

    @ParameterizedTest(name = "url {0}")
    @ValueSource(strings = {"http://git.example/a.git", "git@git.example:a.git", "ssh://git.example/a.git", "file:///etc",
            "git://git.example/a.git", "https://", "https://moi:secret@git.example/a.git", "https://git.example/a b.git",
            "https://git.example/a.git\n--upload-pack=x", "--upload-pack=x"})
    @DisplayName("dépôt : https seulement, avec un hôte, sans identifiant dans l'URL")
    void repositoryUrl(String url) {
        refused(options(o -> {
            o.setProgram("main.sas");
            o.setRepository(repository(url));
        }), "options.repository.url");
    }

    @Test
    @DisplayName("dépôt : révision, sous-dossier et utilisateur sûrs")
    void repositoryFields() {
        SASOptions base = options(o -> o.setProgram("main.sas"));
        GitLibrary revision = repository("https://git.example/a.git");
        revision.setRevision("--upload-pack=x");
        base.setRepository(revision);
        refused(base, "options.repository.revision");
        revision.setRevision("main $(id)");
        refused(base, "options.repository.revision");

        GitLibrary path = repository("https://git.example/a.git");
        path.setPath("../../etc");
        base.setRepository(path);
        refused(base, "options.repository.path");
        path.setPath("/abs");
        refused(base, "options.repository.path");

        GitLibrary user = repository("https://git.example/a.git");
        user.setUsername("moi\nEOF");
        base.setRepository(user);
        refused(base, "options.repository.username");
        user.setUsername("-c");
        refused(base, "options.repository.username");
    }

    @ParameterizedTest(name = "output {0}")
    @ValueSource(strings = {"energie-demo/rapports", "s3a://energie-demo/x", "s3://Energie/x", "s3://ab/x", "s3://energie-demo/a b",
            "s3://energie-demo/../autre", "s3://energie-demo/x\n--publish", "https://energie-demo/x", "s3://energie_demo/x"})
    @DisplayName("output : s3://<bucket>[/<préfixe>] seulement")
    void output(String output) {
        refused(options(o -> {
            o.setLines(List.of("data a; run;"));
            o.setOutput(output);
        }), "options.output");
    }

    @Test
    @DisplayName("bucket de output, et LIBNAME S3 sans clés des lignes (commentaires ignorés, clés = laissé à l'utilisateur)")
    void buckets() {
        assertThat(SasPrograms.outputBucket("s3://energie-demo/rapports/")).isEqualTo("energie-demo");
        SASOptions o = options(x -> x.setLines(List.of(
                "libname brut s3 's3://energie-demo/brut/';",
                "/* libname vieux s3 's3://ancien-bucket/x'; */",
                "LIBNAME cles S3 \"s3://autre-bucket/x\" accesskey=\"${secret:K}\" secretkey=\"${secret:S}\";",
                "data a; set brut.conso; run; libname out s3 's3://energie-demo/out' region='eu-west-1';")));
        assertThat(SasPrograms.libnameS3Buckets(o)).containsExactly("energie-demo", "energie-demo");
        assertThat(SasPrograms.libnameS3Buckets(options(x -> x.setProgram("main.sas")))).isEmpty();
    }
}

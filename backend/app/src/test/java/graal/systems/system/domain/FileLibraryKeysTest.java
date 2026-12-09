// SPDX-License-Identifier: Apache-2.0
package graal.systems.system.domain;

import graal.systems.system.FileLibrary;
import graal.systems.system.Job;
import graal.systems.system.PyPiLibrary;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.List;

/**
 * Une bibliothèque {@code file} sans clé est refusée à l'écriture du job (400 nommé), pas à son lancement (500
 * « Key cannot be empty » du SDK S3, mesuré le 2026-10-29 avec graalctl contre k3d).
 */
class FileLibraryKeysTest {

    private static FileLibrary file(String key) {
        FileLibrary library = new FileLibrary();
        library.setKey(key);
        return library;
    }

    private static Job job(graal.systems.system.Library... libraries) {
        Job job = new Job();
        job.setLibraries(List.of(libraries));
        return job;
    }

    @Test
    void aFileLibraryWithAKeyPasses() {
        StepVerifier.create(JobManager.checkFileLibraryKeys(job(file("1eb0ccae"), new PyPiLibrary()))).verifyComplete();
    }

    @Test
    void noLibraryPasses() {
        StepVerifier.create(JobManager.checkFileLibraryKeys(new Job())).verifyComplete();
    }

    @Test
    void aBlankKeyIsAMissingParameterThatNamesTheLibrary() {
        StepVerifier.create(JobManager.checkFileLibraryKeys(job(file("ok"), file(""))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e)
                        .hasMessageContaining("MISSING_PARAMETER").hasMessageContaining("libraries[1].key"))
                .verify();
        StepVerifier.create(JobManager.checkFileLibraryKeys(job(file(null))))
                .expectErrorSatisfies(e -> org.assertj.core.api.Assertions.assertThat(e).hasMessageContaining("libraries[0].key"))
                .verify();
    }
}

package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Security review of #439: the trust store of a dedicated engine is reused only if its content is the expected PEM. */
class PinnedCertificatesTest {

    private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIBfaux\n-----END CERTIFICATE-----\n";

    @Test
    @DisplayName("un sous-répertoire 0700 ; un fichier présent sous le bon nom mais au contenu altéré est remplacé, jamais réutilisé")
    void aTamperedFileIsReplaced(@TempDir Path tmp) throws Exception {
        Path pinned = PinnedCertificates.file(tmp, PEM);
        assertThat(pinned.getParent()).isEqualTo(tmp.resolve(PinnedCertificates.DIRECTORY));
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(pinned.getParent()))).isEqualTo("rwx------");
        assertThat(Files.readString(pinned, StandardCharsets.US_ASCII)).isEqualTo(PEM);

        // Same name, other content (another certificate an attacker would like graal-api to trust): replaced.
        Files.writeString(pinned, "-----BEGIN CERTIFICATE-----\nMIIBautre\n-----END CERTIFICATE-----\n", StandardCharsets.US_ASCII);
        assertThat(PinnedCertificates.file(tmp, PEM)).isEqualTo(pinned);
        assertThat(Files.readString(pinned, StandardCharsets.US_ASCII)).isEqualTo(PEM);

        // The permissions of a directory opened meanwhile are set back to 0700.
        Files.setPosixFilePermissions(pinned.getParent(), PosixFilePermissions.fromString("rwxrwxrwx"));
        PinnedCertificates.file(tmp, PEM);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(pinned.getParent()))).isEqualTo("rwx------");
    }

    @Test
    @DisplayName("le répertoire des certificats remplacé par un lien symbolique : refusé")
    void aSymbolicLinkIsRefused(@TempDir Path tmp) throws Exception {
        Path elsewhere = Files.createDirectory(tmp.resolve("ailleurs"));
        Files.createSymbolicLink(tmp.resolve(PinnedCertificates.DIRECTORY), elsewhere);
        assertThatThrownBy(() -> PinnedCertificates.file(tmp, PEM)).isInstanceOf(UncheckedIOException.class)
                .hasMessageContaining("not a plain directory");
        try (var files = Files.list(elsewhere)) {
            assertThat(files).isEmpty();
        }
    }
}

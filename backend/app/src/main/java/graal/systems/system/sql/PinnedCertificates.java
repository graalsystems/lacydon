package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;

/**
 * The certificate of a dedicated SQL engine (ADR 0100, lot 2) as the trust store of the Trino JDBC driver, which reads
 * a PEM FILE ({@code SSLTrustStorePath}). Public data, but it decides whom graal-api trusts: one file per certificate,
 * named by its SHA-256, in a directory of graal-api's temporary directory (an emptyDir: its root filesystem is
 * read-only) that only graal-api's user can enter (0700, never a symbolic link), written atomically.
 *
 * <p>Security review of #439: a file already there is reused only if its CONTENT is the expected PEM — a name is not a
 * proof (another process of the pod, or a previous bug, could have left anything under it); otherwise it is replaced.</p>
 */
final class PinnedCertificates {

    static final String DIRECTORY = "graal-dw-pins";

    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    private PinnedCertificates() {
    }

    static Path file(String pem) {
        return file(Path.of(System.getProperty("java.io.tmpdir")), pem);
    }

    static Path file(Path temporaryDirectory, String pem) {
        try {
            byte[] bytes = pem.getBytes(StandardCharsets.US_ASCII);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            Path directory = privateDirectory(temporaryDirectory.resolve(DIRECTORY));
            Path target = directory.resolve("graal-dw-" + digest + ".pem");
            if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Arrays.equals(Files.readAllBytes(target), bytes)) {
                return target;
            }
            Path temporary = Files.createTempFile(directory, "graal-dw-", ".tmp");
            Files.write(temporary, bytes);
            Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            return target;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The directory, created 0700 if absent; refused if it is a symbolic link or not a directory; set back to 0700. */
    static Path privateDirectory(Path directory) throws IOException {
        boolean posix = directory.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            try {
                if (posix) {
                    Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
                } else {
                    Files.createDirectory(directory);
                }
            } catch (FileAlreadyExistsException raced) {
                // created meanwhile by another call: checked below like any existing one
            }
        }
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("the directory of pinned certificates is not a plain directory: " + directory);
        }
        if (posix) {
            // Owned by graal-api's user (else setting the permissions fails), and nobody else may enter it.
            Files.setPosixFilePermissions(directory, OWNER_ONLY);
        }
        return directory;
    }
}

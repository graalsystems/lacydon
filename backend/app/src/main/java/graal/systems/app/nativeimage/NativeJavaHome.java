package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.core.NativeDetector;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * Sets {@code java.home} in the native binary (native workstream, ADR 0107 "Native"), where GraalVM leaves it
 * NULL. Some libraries read it without a guard: the Azure SDK ({@code
 * JdkHttpClientBuilder#getNetworkProperties}, client built by {@code AzureBucketStorageAdapter} at startup) did
 * {@code Paths.get(null, "conf", "net.properties")}, and the binary stopped with a {@code NullPointerException}
 * (2026-11-06). Value set: the folder of the binary — an absent {@code conf/net.properties} is read there as
 * empty; in the image, that folder is read-only. Without a known command path: an EMPTY folder created for the
 * occasion, never the current folder (review of 2026-11-07: a {@code conf/net.properties} dropped there would
 * set the HTTP proxy of the Azure client). On the JVM, nothing changes.
 */
public final class NativeJavaHome {

    private NativeJavaHome() {
    }

    public static void ensure() {
        ensure(NativeDetector.inNativeImage(), ProcessHandle.current().info().command());
    }

    static void ensure(boolean inNativeImage, Optional<String> command) {
        if (!inNativeImage || System.getProperty("java.home") != null) {
            return;
        }
        String home = command.map(Path::of).map(Path::toAbsolutePath).map(Path::getParent).map(Path::toString)
                .orElseGet(NativeJavaHome::emptyDirectory);
        System.setProperty("java.home", home);
    }

    private static String emptyDirectory() {
        try {
            return Files.createTempDirectory("graal-java-home").toString();
        } catch (IOException e) {
            throw new UncheckedIOException("java.home: no empty directory could be created", e);
        }
    }
}

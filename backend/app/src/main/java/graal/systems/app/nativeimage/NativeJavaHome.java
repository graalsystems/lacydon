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
 * Pose {@code java.home} dans le binaire natif (chantier natif, ADR 0107 « Natif »), où GraalVM le laisse NUL. Des
 * bibliothèques le lisent sans garde : le SDK Azure ({@code JdkHttpClientBuilder#getNetworkProperties}, client construit
 * par {@code AzureBucketStorageAdapter} au démarrage) faisait {@code Paths.get(null, "conf", "net.properties")}, et le
 * binaire s'arrêtait en {@code NullPointerException} (2026-11-06). Valeur posée : le dossier du binaire — un
 * {@code conf/net.properties} absent y est lu comme vide ; dans l'image, ce dossier est en lecture seule. Sans chemin de
 * commande connu : un dossier VIDE créé pour l'occasion, jamais le dossier courant (revue du 2026-11-07 : un
 * {@code conf/net.properties} déposé là y fixerait le mandataire HTTP du client Azure). Sur la JVM, rien ne change.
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
            throw new UncheckedIOException("java.home : aucun dossier vide n'a pu être créé", e);
        }
    }
}

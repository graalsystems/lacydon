package graal.systems.app.nativeimage;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/** Les noms des classes d'un ensemble de paquets du classpath, sans les charger (indices du binaire natif). */
final class ClasspathTypes {

    private ClasspathTypes() {
    }

    /**
     * {@code packages} en chemins ({@code "liquibase/change/"}), sous-paquets compris. Écartés : {@code package-info},
     * {@code module-info}, et les classes ENGENDRÉES ({@code $$} de CGLIB, {@code __} de l'AOT de Spring), que le
     * binaire connaît déjà.
     */
    static Set<String> in(ClassLoader classLoader, List<String> packages) {
        return scan(classLoader, packages, "**/*.class");
    }

    /** Comme {@link #in}, mais les classes du paquet LUI-MÊME seulement, sans ses sous-paquets. */
    static Set<String> directlyIn(ClassLoader classLoader, List<String> packages) {
        return scan(classLoader, packages, "*.class");
    }

    private static Set<String> scan(ClassLoader classLoader, List<String> packages, String pattern) {
        var resolver = new PathMatchingResourcePatternResolver(classLoader);
        Set<String> types = new TreeSet<>();
        try {
            for (String pkg : packages) {
                for (Resource r : resolver.getResources("classpath*:" + pkg + pattern)) {
                    String url = r.getURL().toString();
                    String path = url.substring(url.lastIndexOf(pkg));
                    String name = path.substring(0, path.length() - ".class".length()).replace('/', '.');
                    if (name.endsWith("package-info") || name.endsWith("module-info") || name.contains("$$") || name.contains("__")) {
                        continue;
                    }
                    types.add(name);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("classes illisibles sur le classpath : " + packages, e);
        }
        return types;
    }
}

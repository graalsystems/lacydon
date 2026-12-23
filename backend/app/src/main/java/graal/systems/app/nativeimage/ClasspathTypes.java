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

/** The class names of a set of classpath packages, without loading them (hints of the native binary). */
final class ClasspathTypes {

    private ClasspathTypes() {
    }

    /**
     * {@code packages} as paths ({@code "liquibase/change/"}), sub-packages included. Excluded: {@code
     * package-info}, {@code module-info}, and GENERATED classes ({@code $$} from CGLIB, {@code __} from Spring AOT),
     * which the binary already knows.
     */
    static Set<String> in(ClassLoader classLoader, List<String> packages) {
        return scan(classLoader, packages, "**/*.class");
    }

    /** Like {@link #in}, but the classes of the package ITSELF only, without its sub-packages. */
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
            throw new UncheckedIOException("unreadable classes on the classpath: " + packages, e);
        }
        return types;
    }
}

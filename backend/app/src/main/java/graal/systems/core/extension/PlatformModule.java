package graal.systems.core.extension;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import java.util.List;

/**
 * An add-on module: a jar placed on the classpath of {@code graal-api}, next to the platform
 * (ADR 0130). The platform works without any; it never names one.
 *
 * <h2>How a module gets in</h2>
 * <p>Its jar carries {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}:
 * Spring Boot loads its {@code @AutoConfiguration} classes after those of the platform, and one of
 * them declares a bean of this type. No scan of the platform covers the module's packages, and no
 * bean of the platform is replaced: a module <em>adds</em> beans of the types of this package.</p>
 *
 * <h2>What the platform refuses at startup</h2>
 * <p>An unknown {@link #extensionApi()}, two modules with the same {@link #id()}, a migration outside the
 * module's own schema, or the absence of a module that {@link #guardsData()}: a half-installed module
 * would let the platform serve what the module was meant to restrict.</p>
 *
 * <p>The bean is created BEFORE the migrations run: it must not depend on anything that reads the
 * database.</p>
 */
public interface PlatformModule {

    /**
     * The version of the extension points of this package. It only changes when an existing type
     * changes in an incompatible way; adding a type or a default method does not change it.
     */
    int EXTENSION_API = 1;

    /** Stable identifier: lowercase letters, digits and dashes ({@code [a-z][a-z0-9-]{1,62}}). */
    String id();

    /** What the console displays. */
    String name();

    /** The version of the module, for humans: it is never compared. */
    String version();

    /**
     * The {@link #EXTENSION_API} the module was compiled with: {@code return PlatformModule.EXTENSION_API;}.
     * It is a constant, so the compiler copies its value into the module: this method returns the version
     * of the platform the module was built against, not that of the one it runs in.
     */
    int extensionApi();

    /** The capabilities the module brings, as stable words the console can test. */
    default List<String> features() {
        return List.of();
    }

    /** The module's own tables. They run after those of the platform, under the same lock. */
    default List<ModuleMigration> migrations() {
        return List.of();
    }

    /**
     * True when the module restricts access to data. Once installed, the platform refuses to start
     * without it — an image deployed by mistake would otherwise lift the restriction without a word —
     * until the operator names it in {@code graal.modules.removed}.
     */
    default boolean guardsData() {
        return false;
    }
}

package graal.systems.app;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import org.junit.jupiter.api.Tag;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * An architecture or contract <strong>guard</strong> (workstream C7 of the 2026-09-27 review):
 * it replaces a boundary that the merge of the poms (C8) will remove, or keeps a promise of the
 * contract. It is BLOCKING: the surefire execution {@code guards} of {@code app/pom.xml} runs it
 * with {@code testFailureIgnore=false} hard-coded, while the rest of the suite still tolerates
 * its red tests (C9). The default execution excludes it, so that it only runs once.
 *
 * <p>{@link Inherited}: classes that inherit from a guard (the full context tests) are
 * guards too.</p>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Inherited
@Tag(Guard.TAG)
public @interface Guard {

    /** The JUnit tag that {@code app/pom.xml} filters on ({@code groups} / {@code excludedGroups}). */
    String TAG = "guard";
}

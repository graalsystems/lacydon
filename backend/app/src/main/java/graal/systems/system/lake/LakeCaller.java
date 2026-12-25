package graal.systems.system.lake;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.system.LakeSession;
import graal.systems.system.adapter.DedicatedEngineCatalogAdapter;

/** Who the engine is asking about: the first column of the table of decisions (ADR 0133). */
record LakeCaller(Kind kind, LakeSession session) {

    enum Kind {
        /** {@code graal_reader} itself: it may only take a reading session, never read. */
        READER_ACCOUNT,
        /** {@code graal_writer} itself: it may only take a writing session. */
        WRITER_ACCOUNT,
        /** Any other account of the engine: the file rules decide, and it has nothing to do with the lake. */
        OTHER_ACCOUNT,
        /** A session that reads, or plans a read. */
        READER,
        /** The statement graal-api composes to write the table output of a SQL job. */
        JOB_WRITER,
        /** Table maintenance. */
        MAINTENANCE,
        /** A name that looks like a session and is none that graal-api writes. */
        NOBODY
    }

    static LakeCaller of(String user) {
        if (DedicatedEngineCatalogAdapter.READER_USER.equals(user)) {
            return new LakeCaller(Kind.READER_ACCOUNT, null);
        }
        if (DedicatedEngineCatalogAdapter.WRITER_USER.equals(user)) {
            return new LakeCaller(Kind.WRITER_ACCOUNT, null);
        }
        if (!(user.startsWith("lake~") || user.startsWith("plan~") || user.startsWith("lakew~"))) {
            return new LakeCaller(Kind.OTHER_ACCOUNT, null);
        }
        LakeSession session = LakeSession.parse(user).orElse(null);
        if (session == null) {
            return new LakeCaller(Kind.NOBODY, null);
        }
        if (session.use() != LakeSession.Use.WRITE) {
            return new LakeCaller(Kind.READER, session);
        }
        if (session.principal() == LakeSession.Principal.JOB) {
            return new LakeCaller(Kind.JOB_WRITER, session);
        }
        if (LakeSession.MAINTENANCE.equals(session)) {
            return new LakeCaller(Kind.MAINTENANCE, session);
        }
        return new LakeCaller(Kind.NOBODY, null);
    }

    boolean isSession() {
        return this.kind == Kind.READER || this.kind == Kind.JOB_WRITER || this.kind == Kind.MAINTENANCE;
    }

    /** Nobody is reading: the values are neither masked nor filtered, the read is refused instead. */
    boolean isJob() {
        return this.session != null && this.session.principal() == LakeSession.Principal.JOB;
    }

    /**
     * The platform itself (a platform token, the maintenance of the tables): no module is asked about it nor told of it.
     * It is no client of the organization, and the engine refuses to rewrite a table it gets a filter or a mask for.
     */
    boolean isPlatform() {
        return this.session != null && this.session.principal() == LakeSession.Principal.SYSTEM;
    }

    /** A listener is told of the read: not when only a plan is asked, nor for the platform itself. */
    boolean isRecorded() {
        return this.session != null && this.session.use() != LakeSession.Use.PLAN && !isPlatform();
    }
}

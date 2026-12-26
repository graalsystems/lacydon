package graal.systems.system;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.Getter;
import lombok.Setter;

/**
 * A data warehouse on a database whose kind an add-on module declares (ADR 0140): the common fields of an external
 * engine, and the identifier of the kind.
 */
public class ModuleOptions extends ExternalDataWarehouseOptions {

    @Getter
    @Setter
    private String kind;

    /** Set in memory by the server before a connection: never written, never read from a body. */
    private transient DatabaseKinds.Declared declared;

    public DatabaseKinds.Declared declaredKind() {
        return this.declared;
    }

    /** Looks the kind up; {@code null} when no installed module declares it any more. */
    public ModuleOptions resolve(DatabaseKinds kinds) {
        this.declared = kinds.find(this.kind);
        return this;
    }
}

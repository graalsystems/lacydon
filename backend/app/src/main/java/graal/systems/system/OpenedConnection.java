// SPDX-License-Identifier: Apache-2.0
package graal.systems.system;

/** A connection of a project with the value of its secret (ADR 0102), opened for a workflow step. */
public record OpenedConnection(DataConnection connection, String secret) {

    @Override
    public String toString() {
        return "OpenedConnection[" + (this.connection == null ? null : this.connection.getId()) + "]";
    }
}

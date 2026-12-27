package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.util.Set;

/**
 * The sockets the Oracle driver forgets (ADR 0141). When a connection ends on a failure it did not foresee, such as a
 * certificate nobody signed or an answer it cannot read, the driver reports the failure and leaves the socket open,
 * for as long as the other side wishes: whoever declares a server decides how many of them graal-api keeps.
 *
 * <p>The driver hands out no reference to a socket. But all those of its asynchronous path are registered with ONE
 * selector, which is read here by reflection, and each still carries the address object it was given: that object is
 * what tells the sockets of one attempt from the others. {@code OracleRedirectTest} counts what stays open, with the
 * driver of the build.</p>
 */
@Slf4j
final class OracleSockets {

    private OracleSockets() {
    }

    /** On first use: the driver has started its selector by then. */
    private static final class Multiplexer {
        private static final Selector SELECTOR = selector();

        private static Selector selector() {
            try {
                Field instance = Class.forName("oracle.net.nt.TcpMultiplexer$LazyHolder").getDeclaredField("INSTANCE");
                instance.setAccessible(true);
                Object multiplexer = instance.get(null);
                Field selector = multiplexer.getClass().getDeclaredField("selector");
                selector.setAccessible(true);
                return (Selector) selector.get(multiplexer);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                log.warn("This version of the Oracle driver hides its sockets: those of a failed connection stay open until "
                        + "the server closes them", e);
                return null;
            }
        }
    }

    /** The same address and name, in an object of its own: to give to the driver for one attempt. */
    static InetAddress mark(InetAddress address) {
        try {
            // The name the address was resolved from, or its digits: no lookup.
            return InetAddress.getByAddress(new InetSocketAddress(address, 0).getHostString(), address.getAddress());
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The socket opened to this very object, {@code null} if there is none or none any more. To be asked while the
     * driver works: once it is done with a connection, failed or not, it takes the socket off its selector.
     */
    static SocketChannel find(InetAddress mark) {
        try {
            for (SelectionKey key : Multiplexer.SELECTOR == null ? Set.<SelectionKey>of() : Multiplexer.SELECTOR.keys()) {
                if (key.channel() instanceof SocketChannel socket && leadsTo(socket, mark)) {
                    return socket;
                }
            }
        } catch (ClosedSelectorException e) {
            log.warn("The Oracle driver has stopped its selector", e);
        }
        return null;
    }

    /** Closes this socket, now. */
    static void close(SocketChannel socket) {
        try {
            socket.close();
            // The system lets go of it at the next move of the selector: now, not at the next connection.
            Multiplexer.SELECTOR.wakeup();
        } catch (IOException | ClosedSelectorException e) {
            log.warn("The socket of a failed Oracle connection was not closed", e);
        }
    }

    private static boolean leadsTo(SocketChannel socket, InetAddress mark) {
        try {
            return socket.getRemoteAddress() instanceof InetSocketAddress remote && remote.getAddress() == mark;
        } catch (IOException e) {
            return false; // Closed already.
        }
    }
}

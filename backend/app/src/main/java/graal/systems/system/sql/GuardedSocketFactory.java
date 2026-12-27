package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import graal.systems.core.net.DestinationPolicy;

import javax.net.SocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The sockets mssql-jdbc opens for graal-api: each one applies the destination rule to the address it is about to
 * dial. A SQL Server answers a login with the server to go to instead (routing, which Azure SQL really uses, towards
 * public addresses) or with a mirroring partner: the rule applied to the declared host applies to those too.
 * Connections only: for a partner named {@code host\instance}, the driver first asks that host for its port in one
 * UDP datagram, which no factory sees.
 *
 * <p>The driver is given a class NAME and one string ({@code socketFactoryClass},
 * {@code socketFactoryConstructorArg}) and instantiates it itself, hence a public class and a registry: the string is
 * the key of the rule of one connection, held while that connection opens. Afterwards no factory can be made for it:
 * a later reconnection of the driver fails.</p>
 */
public final class GuardedSocketFactory extends SocketFactory {

    private static final Map<String, DestinationPolicy> RULES = new ConcurrentHashMap<>();

    private final DestinationPolicy policy;

    public GuardedSocketFactory(String key) {
        this.policy = RULES.get(key);
        if (this.policy == null) {
            throw new IllegalStateException("no destination rule for this connection");
        }
    }

    static String register(DestinationPolicy policy) {
        String key = UUID.randomUUID().toString();
        RULES.put(key, policy);
        return key;
    }

    static void forget(String key) {
        RULES.remove(key);
    }

    @Override
    public Socket createSocket() {
        return new GuardedSocket(this.policy);
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return connected(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
        return connected(new InetSocketAddress(host, port), new InetSocketAddress(localHost, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return connected(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
        return connected(new InetSocketAddress(address, port), new InetSocketAddress(localAddress, localPort));
    }

    private Socket connected(InetSocketAddress to, SocketAddress from) throws IOException {
        Socket socket = createSocket();
        try {
            if (from != null) {
                socket.bind(from);
            }
            socket.connect(to);
            return socket;
        } catch (IOException e) {
            socket.close();
            throw e;
        }
    }

    /** {@code connect(endpoint)} goes through the two-argument form: one place to check. */
    private static final class GuardedSocket extends Socket {

        private final DestinationPolicy policy;

        GuardedSocket(DestinationPolicy policy) {
            this.policy = policy;
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress to) || to.isUnresolved()) {
                throw new SocketException("destination refused");
            }
            try {
                // The name, if the driver resolved one, and the very address that is dialed.
                this.policy.check(to.getHostString(), name -> new InetAddress[]{to.getAddress()});
            } catch (DestinationPolicy.RefusedDestinationException e) {
                throw new SocketException("destination refused: " + e.getMessage());
            }
            super.connect(endpoint, timeout);
        }
    }
}

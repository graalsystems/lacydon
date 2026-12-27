package graal.systems.system.sql;

/*-
 * #%L
 * Graal Platform
 * %%
 * Copyright (C) 2024 GraalSystems
 * SPDX-License-Identifier: Apache-2.0
 * #L%
 */

import oracle.jdbc.OracleHostnameResolver;
import oracle.jdbc.TraceEventListener;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.channels.SocketChannel;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One call of the Oracle driver to ONE address of ours (ADR 0141). It ends in a connection, in a failure, or in the
 * place the listener sends the caller to, which {@link OracleTransport} then dials, or refuses to.
 *
 * <p>A redirect is a whole connect descriptor, and the driver would obey all of it: other hosts, but also how many
 * times to try them, how long to wait in between, through which proxy, with which wallet of this machine. Nothing in
 * the driver turns that off, but it calls back at the two points that matter:</p>
 * <ul>
 *   <li>it asks for the addresses of each host. Ours before it dials; from then on the host comes from the listener,
 *       and gets an address nobody can reach;</li>
 *   <li>it reports each address it could not reach, with the place it stood for. There is nothing left for it to
 *       try, ours or not: it is stopped there.</li>
 * </ul>
 * <p>This rests on the order the driver works in, so {@code OracleRedirectTest} plays hostile listeners to the real
 * driver.</p>
 */
final class OracleAttempt implements OracleHostnameResolver, TraceEventListener, Executor {

    /** Where a listener sends the caller: three words of its descriptor, and nothing else of it. */
    record Place(String protocol, String host, int port) {
    }

    /** The broadcast address: a TCP connection to it fails at once, without a packet. */
    private static final byte[] NOWHERE = {(byte) 255, (byte) 255, (byte) 255, (byte) 255};

    private final InetAddress address;
    private final CompletableFuture<Connection> outcome = new CompletableFuture<>();
    private volatile boolean dialing;
    private volatile SocketChannel socket;
    private volatile boolean redirected;
    private volatile Place place;
    private volatile String unreachable;

    OracleAttempt(InetAddress address) {
        this.address = OracleSockets.mark(address);
    }

    /**
     * The connection, or {@code null} when the listener sent the caller to {@link #redirect}. Why there is neither
     * is always an {@link SQLException}: an answer the driver did not expect also comes out of it as a
     * {@code NullPointerException}. {@code limit} is a safety net, a little longer than the driver's own. Without a
     * connection, no socket of this attempt stays open.
     */
    Connection connection(CompletionStage<? extends Connection> opening, Duration limit) throws SQLException {
        opening.whenComplete((connection, failure) -> {
            if (failure != null) {
                // The caller may have left before the driver opened its socket.
                hangUp();
                this.outcome.completeExceptionally(failure);
            } else if (!this.outcome.complete(connection)) {
                close(connection);
            }
        });
        Connection opened = null;
        try {
            opened = outcome(limit);
            return opened;
        } finally {
            if (opened == null) {
                hangUp();
            }
        }
    }

    private Connection outcome(Duration limit) throws SQLException {
        try {
            return this.outcome.get(limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw abandoned(new SQLTimeoutException("no connection after " + limit));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw abandoned(new SQLException("interrupted while connecting"));
        } catch (ExecutionException e) {
            if (this.place != null) {
                return null;
            }
            if (this.unreachable != null) {
                throw new SQLException("unreachable: " + this.unreachable, "08001", e.getCause());
            }
            throw asSql(e.getCause());
        }
    }

    /** Where the listener sent the caller, {@code null} otherwise. */
    Place redirect() {
        return this.place;
    }

    // ── What the driver asks ───────────────────────────────────────────────────────────────────

    @Override
    public InetAddress[] getAllByName(String host) throws UnknownHostException {
        if (!this.dialing) {
            return new InetAddress[]{this.address};
        }
        this.redirected = true;
        return new InetAddress[]{InetAddress.getByAddress(host, NOWHERE)};
    }

    @Override
    public boolean isDesiredEvent(JdbcExecutionEvent event) {
        return event == JdbcExecutionEvent.VIP_RETRY;
    }

    /** An address could not be reached: message, protocol, host, port, and more. */
    @Override
    public Object onExecutionEventReceived(JdbcExecutionEvent event, Object userContext, Object... params) {
        this.unreachable = params.length == 0 ? "" : String.valueOf(params[0]);
        if (this.redirected && params.length > 3 && params[1] instanceof String protocol
                && params[2] instanceof String host && params[3] instanceof Integer port) {
            this.place = new Place(protocol, host, port);
        }
        Stop stop = new Stop();
        this.outcome.completeExceptionally(stop);
        throw stop;
    }

    @Override
    public Object roundTrip(Sequence sequence, TraceContext context, Object userContext) {
        return userContext;
    }

    /** Each step of the driver, from the first answer of the network on. Never refused: it also closes a socket so. */
    @Override
    public void execute(Runnable task) {
        this.dialing = true;
        if (this.socket == null) {
            this.socket = OracleSockets.find(this.address);
        }
        Thread.ofVirtual().name("oracle-connect").start(task);
    }

    // ── The end ────────────────────────────────────────────────────────────────────────────────

    /** The driver may have forgotten its socket ({@link OracleSockets}). */
    private void hangUp() {
        SocketChannel left = this.socket != null ? this.socket : OracleSockets.find(this.address);
        if (left != null) {
            OracleSockets.close(left);
        }
    }

    private SQLException abandoned(SQLException reason) {
        if (!this.outcome.completeExceptionally(reason) && !this.outcome.isCompletedExceptionally()) {
            // Opened in the meantime: nobody will use it.
            close(this.outcome.join());
        }
        return reason;
    }

    private static void close(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            // Nobody uses it.
        }
    }

    private static SQLException asSql(Throwable raw) {
        Throwable cause = raw instanceof CompletionException && raw.getCause() != null ? raw.getCause() : raw;
        return cause instanceof SQLException sql ? sql
                : new SQLException(cause.getClass().getSimpleName() + ": " + cause.getMessage(), cause);
    }

    /** Ends the driver's work: it goes on after any {@code Exception}. */
    private static final class Stop extends Error {
        private Stop() {
            super("nothing else to try", null, false, false);
        }
    }
}
